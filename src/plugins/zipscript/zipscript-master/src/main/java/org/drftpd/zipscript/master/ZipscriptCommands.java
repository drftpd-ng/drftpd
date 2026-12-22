/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package org.drftpd.zipscript.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.master.commands.*;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.Checksum;
import org.drftpd.master.network.Session;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.vfs.*;
import org.drftpd.slave.exceptions.FileExistsException;
import org.drftpd.zipscript.common.sfv.AsyncResponseSFVInfo;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.master.sfv.RescanOptions;
import org.drftpd.zipscript.master.sfv.SFVGenerator;
import org.drftpd.zipscript.master.sfv.ZipscriptIssuer;
import org.drftpd.zipscript.master.sfv.vfs.ZipscriptVFSDataSFV;
import org.drftpd.zipscript.master.zip.RescanPostProcessDirInterface;
import org.reflections.Reflections;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.Map.Entry;

/**
 * @author djb61
 * @version $Id$
 */
public class ZipscriptCommands extends CommandInterface {

    private static final Logger logger = LogManager.getLogger(ZipscriptCommands.class);

    private final ArrayList<RescanPostProcessDirInterface> _rescanAddons = new ArrayList<>();

    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);

        // Subscribe to events
        AnnotationProcessor.process(this);

        Set<Class<? extends RescanPostProcessDirInterface>> rescanProcesses = new Reflections("org.drftpd")
                .getSubTypesOf(RescanPostProcessDirInterface.class);
        try {
            for (Class<? extends RescanPostProcessDirInterface> rescanProcess : rescanProcesses) {
                RescanPostProcessDirInterface anInterface = rescanProcess.getConstructor().newInstance();
                anInterface.initialize(cManager);
                _rescanAddons.add(anInterface);
            }
        } catch (Exception e) {
            logger.error("Failed to load plugins for org.drftpd.master.commands.zipscript extension point 'RescanPostProcessDir'" +
                    ", possibly the org.drftpd.master.commands.zipscript extension point definition has changed in the plugin.xml", e);
        }
    }

    public CommandResponse doSITE_RESCAN(CommandRequest request) throws ImproperUsageException {

        Session session = request.getSession();
        User user = session.getUserNull(request.getUser());

        RescanOptions options = RescanOptions.parse(request.getArgument());
        boolean recursive = options.recursive;
        boolean forceRescan = options.force;
        boolean deleteBad = options.deleteBad;
        boolean deleteZeroByte = options.deleteZeroByte;
        boolean quiet = options.quiet;
        boolean quick = options.quick;
        boolean markBad = options.markBad;
        boolean makeSfv = options.makeSfv;
        boolean singleFile = false;

        String fileOrPath = options.fileOrPath;
        if (fileOrPath != null && !fileOrPath.startsWith(VirtualFileSystem.separator)
                && !(session instanceof BaseFtpConnection)) {
            throw new ImproperUsageException();
        }

        if (!deleteBad && !deleteZeroByte && !markBad) {
            logger.debug("Disabling forceRescan option as delete bad and zerobyte is not enabled");
            forceRescan = false;
        }
        logger.debug("Rescan options -> recursive: {}, force: {}, deleteBad: {}, deleteZeroByte: {}, quiet: {}, quick: {}, markBad: {}, makeSfv: {}, FileOrPath: {}",
                recursive, forceRescan, deleteBad, deleteZeroByte, quiet, quick, markBad, makeSfv, fileOrPath);

        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");

        LinkedList<DirectoryHandle> dirs = new LinkedList<>();
        if (fileOrPath != null) {
            boolean valid = false;
            String typedPath = fileOrPath;
            try {
                // Resolved the way the VFS does ("..", case, links) for this user: a path hidden from the user
                // (privpath) is treated as if it did not exist, and only the real path is worked on below
                InodeHandle target = RescanAccess.resolve(request.getCurrentDirectory(), fileOrPath, user);
                if (target != null && target.isDirectory()) {
                    dirs.add((DirectoryHandle) target);
                    fileOrPath = target.getPath();
                    valid = true;
                }
                if (target != null && target.isFile()) {
                    if (recursive) {
                        return new CommandResponse(500, "Not possible to recursively work on a single file");
                    }
                    fileOrPath = target.getPath();
                    singleFile = true;
                    valid = true;
                }
            } catch (FileNotFoundException e) {
                logger.debug("Caught FileNotFoundException while checking for file or directory", e);
                // Do nothing, the valid path check will deal with this
            }
            if (!valid) {
                return new CommandResponse(500, typedPath + " is not a valid file or directory");
            }
        } else {
            logger.debug("Adding current working directory ({}) for rescan", request.getCurrentDirectory());
            dirs.add(request.getCurrentDirectory());
        }
        if (singleFile) {
            FileHandle workingFile = new FileHandle(fileOrPath);
            // Make sure the file exists!
            if (!workingFile.exists()) {
                return new CommandResponse(500, "File (" + fileOrPath + ") does not exist");
            }
            DirectoryHandle workingDir = workingFile.getParent();
            SFVInfo workingSFV = null;
            try {
                workingSFV = getSFVInfo(workingDir);
            } catch (NoAvailableSlaveException | SlaveUnavailableException e) {
                session.printOutput(200, "No available slave with sfv for: " + workingDir.getPath());
            }
            if (workingSFV == null) {
                logger.warn("Unable to get SFVInfo from: {}", workingDir.getPath());
                session.printOutput(200, "Unable to obtain SFVInfo, cannot do anything");
            } else {
                session.printOutput(200, "Rescanning single file (" + workingFile.getName() + ") in: " + workingDir.getPath());
                Long sfvChecksum = workingSFV.getEntries().get(workingFile.getName());
                if (sfvChecksum == null) {
                    session.printOutput(200, "File (" + workingFile.getName() + ") does not exist in sfv");
                } else {
                    long fileChecksum;
                    try {
                        if (isQuickVerified(workingFile, sfvChecksum, quick)) {
                            session.printOutput(200, workingFile.getName() + "(skipped, known CRC matches SFV)");
                            doRescanPostProcess(request, workingDir, quiet);
                            return response;
                        }
                        fileChecksum = getFileCheckSum(workingFile, forceRescan);
                        String status = checkSingleFile(session, user, workingFile.getName(), workingFile, sfvChecksum, fileChecksum, deleteZeroByte, deleteBad, markBad, quiet);
                        if (status != null && !status.equals("")) {
                            session.printOutput(200, workingFile.getName() + "(" + status + ")" +
                                    " SFV: " + Checksum.formatChecksum(sfvChecksum) +
                                    " SLAVE: " + Checksum.formatChecksum(fileChecksum));
                        }
                    } catch (FileNotFoundException e) {
                        session.printOutput(200, "SFV: " + Checksum.formatChecksum(sfvChecksum) + " SLAVE: " + workingFile.getName() + " MISSING");
                    } catch (NoAvailableSlaveException e) {
                        session.printOutput(200, "SFV: " + Checksum.formatChecksum(sfvChecksum) + " SLAVE: " + workingFile.getName() + " OFFLINE");
                    }

                    // Run any post processing extensions
                    doRescanPostProcess(request, workingDir, quiet);
                }
            }
        } else {
            logger.debug("Before we start looping dirs list contains {} entries", dirs.size());
            while (dirs.size() > 0 && !session.isAborted()) {  // TODO: should we honour abort here?
                DirectoryHandle workingDir = dirs.poll();
                if (workingDir == null) {
                    logger.error("Found a 'null' entry after polling the directories, skipping");
                    continue;
                }
                if (recursive) {
                    try {
                        int orgSize = dirs.size();
                        dirs.addAll(workingDir.getSortedDirectories(user));
                        logger.debug("Added {} entries as we need to do recursive", (dirs.size() - orgSize));
                    } catch (FileNotFoundException e1) {
                        logger.error("Error recursively listing: {}", workingDir.getPath(), e1);
                        session.printOutput(200, "Error recursively listing: " + workingDir.getPath());
                    }
                }
                SFVInfo workingSFV = null;
                try {
                    workingSFV = getSFVInfo(workingDir);
                } catch (NoAvailableSlaveException | SlaveUnavailableException e) {
                    session.printOutput(200, "No available slave with sfv for: " + workingDir.getPath());
                }
                if (workingSFV == null) {
                    logger.warn("Unable to get SFVInfo from: {}", workingDir.getPath());
                    if (makeSfv) {
                        createMissingSFV(session, user, workingDir, forceRescan);
                    }
                    continue;
                }

                session.printOutput(200, "Rescanning: " + workingDir.getPath());
                for (Entry<String, Long> sfvEntry : workingSFV.getEntries().entrySet()) {
                    if (session.isAborted()) {
                        logger.warn("Breaking this rescan as the session is aborted");
                        break;
                    }
                    FileHandle file;
                    long sfvChecksum = sfvEntry.getValue();
                    String sfvEntryName = sfvEntry.getKey();
                    try {
                        file = workingDir.getFile(sfvEntryName, user);
                        if (!RescanAccess.isVisible(file, user)) {
                            // getFile only checks the directory, a file hidden on its own is not ours to check
                            throw new FileNotFoundException(sfvEntryName);
                        }
                    } catch (FileNotFoundException e) {
                        session.printOutput(200, "SFV: " + Checksum.formatChecksum(sfvChecksum) + " SLAVE: " + sfvEntryName + " MISSING");
                        continue;
                    } catch (ObjectNotValidException e) {
                        session.printOutput(200, "SFV: " + Checksum.formatChecksum(sfvChecksum) + " SLAVE: " + sfvEntryName + " INVALID VFS ENTRY");
                        logger.error("Type error found in VFS, expected file {} and found something else", sfvEntryName, e);
                        continue;
                    }

                    long fileChecksum;
                    try {
                        if (isQuickVerified(file, sfvChecksum, quick)) {
                            continue;
                        }
                        fileChecksum = getFileCheckSum(file, forceRescan);
                    } catch (FileNotFoundException e) {
                        session.printOutput(200, "SFV: " + Checksum.formatChecksum(sfvChecksum) + " SLAVE: " + sfvEntryName + " MISSING");
                        continue;
                    } catch (NoAvailableSlaveException e) {
                        session.printOutput(200, "SFV: " + Checksum.formatChecksum(sfvChecksum) + " SLAVE: " + sfvEntryName + " OFFLINE");
                        continue;
                    }

                    String status = checkSingleFile(session, user, sfvEntryName, file, sfvChecksum, fileChecksum, deleteZeroByte, deleteBad, markBad, quiet);
                    if (status != null && !status.equals("")) {
                        session.printOutput(200, file.getName() + "(" + status + ")" +
                                " SFV: " + Checksum.formatChecksum(sfvChecksum) +
                                " SLAVE: " + Checksum.formatChecksum(fileChecksum));
                    }
                }
                // Run any post processing extensions
                doRescanPostProcess(request, workingDir, quiet);
            }
            if (session.isAborted()) {
                logger.warn("Session was aborted while running rescan");
            }
        }
        return response;
    }

    /**
     * Quick mode: a file whose CRC is already known and matches the SFV is considered verified.
     */
    private boolean isQuickVerified(FileHandle file, long sfvChecksum, boolean quick) throws FileNotFoundException {
        if (!quick) {
            return false;
        }
        long cached = file.getCheckSumCached();
        return cached != 0L && cached == sfvChecksum;
    }

    private long getFileCheckSum(FileHandle file, boolean forceRescan) throws FileNotFoundException, NoAvailableSlaveException {
        return forceRescan ? file.getCheckSumFromSlave() : file.getCheckSum();
    }

    static String checkSingleFile(Session session, User user, String sfvEntryName, FileHandle file, long sfvChecksum, long fileChecksum,
                                   boolean deleteZeroByte, boolean deleteBad, boolean markBad, boolean quiet) {
        long fileSize;
        String status = "";
        try {
            fileSize = file.getSize();
        } catch (FileNotFoundException e) {
            session.printOutput(200, "SFV: " + Checksum.formatChecksum(sfvChecksum) + " SLAVE: " + sfvEntryName + " MISSING");
            return null;
        }
        if (fileChecksum == 0L) {
            if (fileSize == 0L) {
                status = "ZEROBYTE";
                if (deleteZeroByte) {
                    try {
                        // same permissions as DELE, the file stays if the user may not delete it
                        status += RescanAccess.deleteAs(file, user) ? " - deleted" : " - not deleted, permission denied";
                    } catch (FileNotFoundException e) {
                        // File already gone, all is good
                        logger.debug("Tried to delete {}, but file was already gone", file.getName(), e);
                    }
                }
            } else {
                status = "FAILED - failed to checksum file";
            }
        } else if (sfvChecksum == fileChecksum) {
            if (!quiet) {
                status = "OK";
            }
        } else {
            status = "FAILED - checksum mismatch";
            if (markBad) {
                status += markFileBad(file, user);
            } else if (deleteBad) {
                try {
                    if (!RescanAccess.deleteAs(file, user)) {
                        status += " - not deleted, permission denied";
                    }
                } catch (FileNotFoundException e) {
                    // File already gone, all is good
                    logger.debug("Tried to delete {}, but file was already gone", file.getName(), e);
                }
            }
        }
        return status;
    }

    /**
     * Renames a file to name.bad, never overwriting an existing file.
     *
     * @return text to append to the status line
     */
    static String markFileBad(FileHandle file, User user) {
        String badName = file.getName() + RescanOptions.BAD_SUFFIX;
        try {
            FileHandle badFile = new FileHandle(file.getParent().getPath() + VirtualFileSystem.separator + badName);
            if (badFile.exists()) {
                return " - not marked, " + badName + " already exists";
            }
            if (!RescanAccess.renameAs(file, badFile, user)) {
                return " - not renamed, permission denied";
            }
            return " - renamed to " + badName;
        } catch (FileNotFoundException e) {
            // File already gone, all is good
            logger.debug("Tried to rename {}, but file was already gone", file.getName(), e);
        } catch (FileExistsException e) {
            return " - not marked, " + badName + " already exists";
        }
        return "";
    }

    /**
     * Creates <dirname>.sfv from the CRCs of the files in a directory which has no .sfv file at all.
     */
    private void createMissingSFV(Session session, User user, DirectoryHandle dir, boolean forceRescan) {
        if (dir.isRoot() || user == null) {
            return;
        }
        String sfvName = dir.getName() + ".sfv";
        // writing the sfv is an upload into this directory: same permission as STOR
        if (!GlobalContext.getConfig().getVFSPermissions().checkPathPermission("upload", user, dir.getNonExistentFileHandle(sfvName))) {
            session.printOutput(200, "Not creating " + sfvName + ", no upload permission in " + dir.getPath());
            return;
        }
        try {
            Map<String, Long> entries = new HashMap<>();
            FileHandle source = null;
            for (FileHandle file : dir.getFilesUnchecked()) {
                String name = file.getName();
                if (!RescanAccess.isVisible(file, user)) {
                    // an sfv listing files the user cannot see would show their names and CRCs
                    session.printOutput(200, "Not creating " + sfvName + " in " + dir.getPath());
                    return;
                }
                if (name.toLowerCase().endsWith(".sfv")) {
                    // There is an sfv, just not a readable one, leave it alone
                    return;
                }
                if (file.isUploading() || file.getSize() == 0L || !SFVGenerator.isListable(name)) {
                    continue;
                }
                long crc;
                try {
                    crc = getFileCheckSum(file, forceRescan);
                } catch (NoAvailableSlaveException e) {
                    session.printOutput(200, "Not creating " + sfvName + ", " + name + " OFFLINE");
                    return;
                }
                if (crc == 0L) {
                    session.printOutput(200, "Not creating " + sfvName + ", failed to checksum " + name);
                    return;
                }
                entries.put(name, crc);
                if (source == null) {
                    source = file;
                }
            }
            if (source == null) {
                return;
            }
            String content = SFVGenerator.generate(entries);
            ZipscriptIssuer issuer = (ZipscriptIssuer) GlobalContext.getGlobalContext().getSlaveManager()
                    .getProtocolCentral().getIssuerForClass(ZipscriptIssuer.class);
            RemoteSlave rslave = source.getASlaveForFunction();
            String sfvPath = dir.getPath() + VirtualFileSystem.separator + sfvName;
            String index = issuer.issueWriteSFVToSlave(rslave, sfvPath, content);
            SFVInfo written = ((AsyncResponseSFVInfo) rslave.fetchResponse(index)).getSFV();

            FileHandle sfvFile = dir.createFileUnchecked(sfvName, user.getName(), user.getGroup().getName(), rslave);
            sfvFile.setSize(content.getBytes(StandardCharsets.UTF_8).length);
            sfvFile.setCheckSum(written.getChecksum());
            sfvFile.setXfertime(1);
            session.printOutput(200, "Created " + sfvName + " with " + entries.size() + " entries in: " + dir.getPath());
        } catch (FileNotFoundException | NoAvailableSlaveException | SlaveUnavailableException | RemoteIOException
                 | FileExistsException e) {
            logger.warn("Unable to create {} in {}", sfvName, dir.getPath(), e);
            session.printOutput(200, "Unable to create " + sfvName + ": " + e.getMessage());
        }
    }

    private SFVInfo getSFVInfo(DirectoryHandle dirHandle) throws NoAvailableSlaveException, SlaveUnavailableException {
        SFVInfo info = null;
        ZipscriptVFSDataSFV sfvData = new ZipscriptVFSDataSFV(dirHandle);
        try {
            info = sfvData.getSFVInfo();
        } catch (FileNotFoundException e2) {
            // Need to carry on anyway but skip sfv checking, this allows any extensions to run
        } catch (IOException e2) {
            /* Unable to read sfv in this dir, silently ignore so not to add
             * useless output in recursive mode
             */
            logger.debug("Unable to read SFV in {}: {}", dirHandle.getPath(), e2.getMessage());
        }
        return info;
    }

    private void doRescanPostProcess(CommandRequest request, DirectoryHandle workingDir, boolean quiet) {
        for (RescanPostProcessDirInterface rescanAddon : _rescanAddons) {
            CommandRequest workingDirReq = (CommandRequest) request.clone();
            workingDirReq.setCurrentDirectory(workingDir);
            rescanAddon.postProcessDir(workingDirReq, quiet);
        }
    }
}
