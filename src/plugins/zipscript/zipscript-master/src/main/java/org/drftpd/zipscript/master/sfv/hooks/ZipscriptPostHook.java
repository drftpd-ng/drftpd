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
package org.drftpd.zipscript.master.sfv.hooks;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.common.util.Bytes;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandManagerInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.dataconnection.DataConnectionHandler;
import org.drftpd.master.commands.dir.Dir;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.event.UploadRevokedEvent;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.Checksum;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.util.GroupPosition;
import org.drftpd.master.util.RankUtils;
import org.drftpd.master.util.ReplacerUtils;
import org.drftpd.master.util.UploaderPosition;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.common.sfv.SFVStatus;
import org.drftpd.zipscript.master.Percent;
import org.drftpd.zipscript.master.RaceNameMasker;
import org.drftpd.zipscript.master.sfv.SFVTools;
import org.drftpd.zipscript.master.sfv.ZipscriptStrictness;
import org.drftpd.zipscript.master.badfile.BadFileEvent;
import org.drftpd.zipscript.master.badfile.BadFileReason;
import org.drftpd.zipscript.master.sfv.event.SFVMemberTransferEvent;
import org.drftpd.zipscript.master.sfv.vfs.ZipscriptVFSDataSFV;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.InetAddress;
import java.util.*;

import static org.drftpd.master.GlobalContext.getGlobalContext;

/**
 * @author djb61
 * @version $Id$
 */
public class ZipscriptPostHook extends SFVTools {

    private static final Logger logger = LogManager.getLogger(ZipscriptPostHook.class);
    private final ResourceBundle _bundle;

    public ZipscriptPostHook(CommandManagerInterface manager) {
        _bundle = manager.getResourceBundle();
    }

    @CommandHook(commands = "doRETR", priority = 10, type = HookType.POST)
    public void doZipscriptRETRPostCheck(CommandRequest request, CommandResponse response) {

        if (response.getCode() != 226) {
            // Transfer failed, abort checks
            return;
        }
        FileHandle transferFile;
        try {
            transferFile = response.getObject(DataConnectionHandler.TRANSFER_FILE);
        } catch (KeyNotFoundException e) {
            // We don't have a file, we shouldn't have ended up here but return anyway
            return;
        }

        if (ZipscriptStrictness.isNoCheckDir(ConfigLoader.loadPluginConfig("zipscript.conf"),
                transferFile.getParent().getPath())) {
            // nocheck.dirs: no zipscript checks in this directory
            return;
        }

        String transferFileName = transferFile.getName();
        long checksum = response.getObjectLong(DataConnectionHandler.CHECKSUM);
        logger.debug("Running zipscript on retrieved file {} with CRC of {}", transferFileName, checksum);

        if (checksum != 0) {
            response.addComment("Checksum from transfer: " +
                    Checksum.formatChecksum(checksum));

            //compare checksum from transfer to checksum from sfv
            try {
                ZipscriptVFSDataSFV sfvData = new ZipscriptVFSDataSFV(transferFile.getParent());
                SFVInfo sfv = sfvData.getSFVInfo();
                Long sfvChecksum = sfv.getEntries().get(transferFile.getName());

                if (sfvChecksum == null) {
                    // No entry in sfv for this file so nothing to check against
                } else if (checksum == sfvChecksum) {
                    response.addComment(
                            "checksum from transfer matched checksum in .sfv");
                } else {
                    response.addComment(
                            "WARNING: checksum from transfer didn't match checksum in .sfv");
                }
            } catch (NoAvailableSlaveException | SlaveUnavailableException e1) {
                response.addComment(
                        "slave with .sfv offline, checksum not verified");
            } catch (FileNotFoundException e1) {
                // No sfv in this directory, nothing to verify against
            } catch (IOException e1) {
                // continue without verification, but say why
                logger.warn("Unable to read SFV to verify checksum of {}", transferFile.getPath(), e1);
                response.addComment("zipscript - SFV unavailable, IO error: " + e1.getMessage()
                        + ", checksum not verified");
            }
        } else { // slave has disabled download crc

            //response.addComment("Slave has disabled download checksum");
        }
    }

    @CommandHook(commands = "doSTOR", priority = 10, type = HookType.POST)
    public void doZipscriptSTORPostCheck(CommandRequest request, CommandResponse response) {
        // removing this in-case of a bad transfer
		/*if (response.getCode() != 226) {
			// Transfer failed, abort checks
			return;
		}*/
        FileHandle transferFile;
        try {
            transferFile = response.getObject(DataConnectionHandler.TRANSFER_FILE);
        } catch (KeyNotFoundException e) {
            // We don't have a file, we shouldn't have ended up here but return anyway
            return;
        }
        if (!transferFile.exists()) {
            // No point checking the file as it has already been deleted (i.e. an abort)
            return;
        }

        if (ZipscriptStrictness.isNoCheckDir(ConfigLoader.loadPluginConfig("zipscript.conf"),
                transferFile.getParent().getPath())) {
            // nocheck.dirs: no zipscript checks in this directory
            return;
        }

        String transferFileName = transferFile.getName();
        long checksum = response.getObjectLong(DataConnectionHandler.CHECKSUM);
        logger.debug("Running zipscript on stored file {} with CRC of {}", transferFileName, Checksum.formatChecksum(checksum));
        if (!transferFileName.toLowerCase().endsWith(".sfv")) {
            try {
                ZipscriptVFSDataSFV sfvData = new ZipscriptVFSDataSFV(transferFile.getParent());
                SFVInfo sfv = sfvData.getSFVInfo();
                Long sfvChecksum = sfv.getEntries().get(transferFile.getName());

                /*If no exceptions are thrown means that the sfv is available and has a entry
                 * for that file.
                 * With this certain, we can assume that files that have CRC32 = 0 either is a
                 * 0byte file (bug!) or checksummed transfers are disabled(size is different
                 * from 0bytes though).
                 */
                if (sfvChecksum == null) {
                    // No entry in the sfv for this file, just return and allow
                    response.addComment("zipscript - no entry in sfv for file");
                } else if (checksum == sfvChecksum) {
                    // Good! transfer checksum matches sfv checksum
                    response.addComment("checksum match: SLAVE/SFV:" +
                            Checksum.formatChecksum(checksum));
                    if (transferFile.exists() && sfv.getSize() > 0) {
                        try {
                            BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
                            RemoteSlave transferSlave = response.getObject(DataConnectionHandler.TRANSFER_SLAVE);
                            InetAddress transferSlaveInetAddr =
                                    response.getObject(DataConnectionHandler.TRANSFER_SLAVE_INET_ADDRESS);
                            char transferType = response.getObject(DataConnectionHandler.TRANSFER_TYPE);
                            GlobalContext.getEventService().publishAsync(
                                    new SFVMemberTransferEvent(conn, "STOR", transferFile,
                                            conn.getClientAddress(), transferSlave, transferSlaveInetAddr,
                                            transferType, sfvData, sfv, sfvData.getSFVStatus()));
                        } catch (KeyNotFoundException e1) {
                            // one or more bits of information didn't get populated correctly, have to skip the event
                        }
                    }
                } else if (checksum == 0) {
                    // Here we have two conditions:
                    if (transferFile.getSize() == 0) {
                        // The file has checksum = 0 and the size = 0
                        // then it should be deleted.
                        logger.debug("0Byte File, Deleting...");
                        response.addComment("0Byte File, Deleting...");
                        publishBadFile(request, transferFile, BadFileReason.ZERO_BYTE, "");
                        transferFile.deleteUnchecked();
                    } else
                        // The file has checksum = 0, although the size is != 0,
                        // meaning that we are not using checked transfers.
                        response.addComment("checksum match: SLAVE/SFV: DISABLED");
                } else {
                    logger.debug("checksum mismatch: SLAVE: {} SFV: {} - deleting file", Checksum.formatChecksum(checksum), Checksum.formatChecksum(sfvChecksum));
                    response.addComment("checksum mismatch: SLAVE: " +
                            Checksum.formatChecksum(checksum) + " SFV: " +
                            Checksum.formatChecksum(sfvChecksum));
                    response.addComment(" deleting file");
                    response.setMessage("Checksum mismatch, deleting file");
                    publishBadFile(request, transferFile, BadFileReason.BAD_CRC,
                            "SLAVE: " + Checksum.formatChecksum(checksum) + " SFV: " + Checksum.formatChecksum(sfvChecksum));
                    transferFile.deleteUnchecked();
                }
            } catch (NoAvailableSlaveException | SlaveUnavailableException e) {
                response.addComment(
                        "zipscript - SFV unavailable, slave(s) with .sfv file is offline");
            } catch (FileNotFoundException e) {
                // No sfv found in parent dir for this file, skip check
            } catch (IOException e) {
                logger.warn("Unable to read SFV to verify checksum of {}", transferFile.getPath(), e);
                response.addComment(
                        "zipscript - SFV unavailable, IO error: " +
                                e.getMessage());
            }
        } else {
            if (response.getCode() == 226 && deleteInvalidSFV(request, transferFile, response)) {
                return;
            }
            // An .sfv was uploaded: files uploaded before it were never checked against it
            checkFilesUploadedBeforeSFV(transferFile, response);
        }
    }

    /**
     * With "sfv.strict" in zipscript.conf, deletes an uploaded .sfv that is not valid.
     *
     * @return true if the .sfv was deleted. It is kept when it can't be checked.
     */
    private boolean deleteInvalidSFV(CommandRequest request, FileHandle sfvFile, CommandResponse response) {
        if (!ZipscriptStrictness.isStrictSfv(ConfigLoader.loadPluginConfig("zipscript.conf"))) {
            return false;
        }
        try {
            String problem = ZipscriptVFSDataSFV.findStrictProblem(sfvFile);
            if (problem == null) {
                return false;
            }
            logger.info("Deleting {}, invalid sfv: {}", sfvFile.getPath(), problem);
            response.addComment("invalid sfv: " + problem + " - deleting file");
            response.setMessage("Invalid SFV, deleting file");
            publishBadFile(request, sfvFile, BadFileReason.OTHER, "invalid sfv, " + problem + ", file deleted.");
            sfvFile.deleteUnchecked();
            // another session may have read it since the upload
            sfvFile.getParent().removePluginMetaData(SFVInfo.SFVINFO);
            return true;
        } catch (FileNotFoundException e) {
            // The sfv or directory was removed in the meantime
        } catch (NoAvailableSlaveException | SlaveUnavailableException | IOException e) {
            logger.warn("Unable to check {} (sfv.strict), keeping it", sfvFile.getPath(), e);
        }
        return false;
    }

    /**
     * Announce a file that is about to be deleted by the zipscript, see {@link BadFileEvent}.
     */
    private void publishBadFile(CommandRequest request, FileHandle file, BadFileReason reason, String detail) {
        GlobalContext.getEventService().publishAsync(
                new BadFileEvent(request.getUser(), file.getParent(), file.getName(), reason, detail));
    }

    /**
     * When an .sfv is uploaded after some of the files it lists, those files were not checked
     * when they were uploaded because there was no sfv yet (#77). Check them now, using the
     * checksum recorded during their transfer, and delete the ones that don't match, the same
     * way a file uploaded after the sfv is deleted when its checksum doesn't match.
     * Controlled by "sfv.check.existing" in zipscript.conf.
     */
    private void checkFilesUploadedBeforeSFV(FileHandle sfvFile, CommandResponse response) {
        Properties cfg = ConfigLoader.loadPluginConfig("zipscript.conf");
        if (!cfg.getProperty("sfv.check.existing", "true").equalsIgnoreCase("true")) {
            return;
        }
        DirectoryHandle dir = sfvFile.getParent();
        try {
            SFVInfo sfvInfo = new ZipscriptVFSDataSFV(dir).getSFVInfo();
            if (!sfvFile.getName().equalsIgnoreCase(sfvInfo.getSFVFileName())) {
                // The directory's sfv info comes from another .sfv file, leave the files alone
                logger.debug("Not checking existing files in {}: sfv info is from {}, not {}",
                        dir.getPath(), sfvInfo.getSFVFileName(), sfvFile.getName());
                return;
            }
            for (FileHandle file : SFVTools.getFilesNotMatchingSFV(sfvInfo, dir)) {
                try {
                    String slaveChecksum = Checksum.formatChecksum(file.getCheckSumCached());
                    String expectedChecksum = Checksum.formatChecksum(sfvInfo.getEntries().get(file.getName()));
                    logger.info("Deleting {} uploaded before {}: checksum mismatch SLAVE: {} SFV: {}",
                            file.getPath(), sfvFile.getName(), slaveChecksum, expectedChecksum);
                    response.addComment("checksum mismatch: " + file.getName() + " SLAVE: " + slaveChecksum
                            + " SFV: " + expectedChecksum + " - deleting file");
                    // The uploader got credits and stats for this file when it was uploaded, take them back
                    GlobalContext.getEventService().publish(new UploadRevokedEvent(dir, file.getName(),
                            file.getUsername(), file.getSize(), file.getXfertime(), file.lastModified()));
                    GlobalContext.getEventService().publishAsync(new BadFileEvent(file.getUsername(), dir,
                            file.getName(), BadFileReason.BAD_CRC,
                            "SLAVE: " + slaveChecksum + " SFV: " + expectedChecksum));
                    file.deleteUnchecked();
                } catch (FileNotFoundException e) {
                    // Already deleted, nothing to do
                }
            }
        } catch (NoAvailableSlaveException | SlaveUnavailableException e) {
            logger.debug("Slave with {} is offline, not checking files uploaded before it", sfvFile.getPath());
        } catch (FileNotFoundException e) {
            // The sfv or directory was removed in the meantime
        } catch (IOException e) {
            logger.warn("Unable to read {}, not checking files uploaded before it", sfvFile.getPath(), e);
        }
    }

    @CommandHook(commands = "doCWD", priority = 10, type = HookType.POST)
    public void doZipscriptCWDStatsHook(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 250) {
            // CWD failed, abort stats
            return;
        }
        Properties cfg = ConfigLoader.loadPluginConfig("zipscript.conf");
        if (cfg.getProperty("cwd.racestats.enabled", "false").equalsIgnoreCase("true")) {
            addRaceStats(request, response, response.getCurrentDirectory());
        }
    }

    @CommandHook(commands = "doSTOR", priority = 11, type = HookType.POST)
    public void doZipscriptSTORStatsHook(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 226) {
            // STOR failed, abort stats
            return;
        }
        Properties cfg = ConfigLoader.loadPluginConfig("zipscript.conf");
        if (cfg.getProperty("stor.racestats.enabled", "false").equalsIgnoreCase("true")) {
            addRaceStats(request, response, request.getCurrentDirectory());
        }
    }

    @CommandHook(commands = "doDELE", priority = 10, type = HookType.POST)
    public void doZipscriptDELECleanupHook(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 250) {
            // DELE failed, abort cleanup
            return;
        }
        String deleFileName;
        try {
            deleFileName = response.getObject(Dir.FILENAME);
        } catch (KeyNotFoundException e) {
            // We don't have a file, we shouldn't have ended up here but return anyway
            return;
        }
        if (deleFileName.toLowerCase().endsWith(".sfv")) {
            try {
                request.getCurrentDirectory().removePluginMetaData(SFVInfo.SFVINFO);
            } catch (FileNotFoundException e) {
                // No inode to remove sfvinfo from
            }
        }
    }

    private void addRaceStats(CommandRequest request, CommandResponse response, DirectoryHandle dir) {
        // show race stats
        try {
            ZipscriptVFSDataSFV sfvData = new ZipscriptVFSDataSFV(dir);
            SFVInfo sfvInfo = sfvData.getSFVInfo();
            SFVStatus sfvStatus = sfvData.getSFVStatus();
            if (sfvInfo.getSize() <= 0) {
                // an .sfv without a valid entry has no race to show
                return;
            }
            Collection<UploaderPosition> racers = RankUtils.userSort(getSFVFiles(dir, sfvData),
                    "bytes", "high");
            Collection<GroupPosition> groups = RankUtils.topFileGroup(getSFVFiles(dir, sfvData));

            RaceNameMasker masker = RaceNameMasker.load();
            String maskSection = RaceNameMasker.sectionOf(dir);

            String racerline = _bundle.getString("cwd.racers.body");
            String groupline = _bundle.getString("cwd.groups.body");

            Map<String, Object> env = request.getSession().getReplacerEnvironment(null,
                    request.getSession().getUserNull(request.getUser()));

            //Start building race message
            StringBuilder raceTextBuilder = new StringBuilder(_bundle.getString("cwd.racestats.header"));
            raceTextBuilder.append('\n');
            raceTextBuilder.append(_bundle.getString("cwd.racers.header"));
            raceTextBuilder.append('\n');

            //Add racer stats
            int position = 1;

            for (UploaderPosition stat : racers) {
                User raceuser;

                try {
                    raceuser = getGlobalContext().getUserManager()
                            .getUserByName(stat.getUsername());
                } catch (NoSuchUserException e2) {
                    continue;
                } catch (UserFileException e2) {
                    logger.error("Error reading userfile", e2);

                    continue;
                }

                Map<String, Object> raceenv = new HashMap<>();
                raceenv.put("speed", Bytes.formatBytes(stat.getXferspeed()) + "/s");
                raceenv.put("user", masker.user(stat.getUsername(), String.valueOf(raceuser.getGroup()), maskSection));
                raceenv.put("group", masker.groupOf(stat.getUsername(), String.valueOf(raceuser.getGroup()), maskSection));
                raceenv.put("files", "" + stat.getFiles());
                raceenv.put("bytes", Bytes.formatBytes(stat.getBytes()));
                raceenv.put("position", String.valueOf(position));
                raceenv.put("percent", Percent.of(stat.getFiles(), sfvInfo.getSize()) + "%");

                raceTextBuilder.append(ReplacerUtils.jprintf(racerline, raceenv));
                raceTextBuilder.append('\n');
                position++;
            }

            raceTextBuilder.append(_bundle.getString("cwd.racers.footer"));
            raceTextBuilder.append('\n');
            raceTextBuilder.append(_bundle.getString("cwd.groups.header"));
            raceTextBuilder.append('\n');

            //add groups stats
            position = 1;

            for (GroupPosition stat : groups) {
                Map<String, Object> raceenv = new HashMap<>();
                raceenv.put("group", masker.group(stat.getGroupname(), maskSection));
                raceenv.put("position", String.valueOf(position));
                raceenv.put("bytes", Bytes.formatBytes(stat.getBytes()));
                raceenv.put("files", Integer.toString(stat.getFiles()));
                raceenv.put("percent", Percent.of(stat.getFiles(), sfvInfo.getSize()) + "%");
                raceenv.put("speed", Bytes.formatBytes(stat.getXferspeed()) + "/s");
                raceTextBuilder.append(ReplacerUtils.jprintf(groupline, raceenv));
                raceTextBuilder.append('\n');
                position++;
            }

            raceTextBuilder.append(_bundle.getString("cwd.groups.footer"));
            raceTextBuilder.append('\n');

            env.put("completefiles", sfvStatus.getPresent() + "/" + sfvInfo.getSize());
            env.put("totalbytes", Bytes.formatBytes(getSFVTotalBytes(dir, sfvData)));
            env.put("totalspeed", Bytes.formatBytes(getXferspeed(dir, sfvData)) + "/s");
            env.put("totalpercent", Percent.of(sfvStatus.getPresent(), sfvInfo.getSize()) + "%");

            raceTextBuilder.append(_bundle.getString("cwd.totals.body"));
            raceTextBuilder.append('\n');
            raceTextBuilder.append(_bundle.getString("cwd.racestats.footer"));
            raceTextBuilder.append('\n');

            response.addComment(ReplacerUtils.jprintf(raceTextBuilder.toString(), env));

        } catch (SlaveUnavailableException | NoAvailableSlaveException | IOException e) {
            // Error fetching SFV, ignore
            logger.debug("Unable to show race stats for {}: {}", dir.getPath(), e.getMessage());
        }
    }
}
