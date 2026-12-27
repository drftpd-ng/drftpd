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
package org.drftpd.master.commands.list;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.drftpd.common.network.SocketCloser;
import org.drftpd.common.slave.LightRemoteInode;
import org.drftpd.common.vfs.InodeHandleInterface;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.Master;
import org.drftpd.master.commands.*;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.network.*;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.util.LegacyDateTimeFormatter;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.*;
import org.reflections.Reflections;

import java.io.*;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * @author djb61
 * @version $Id$
 */
public class ListHandler extends CommandInterface {

    private static final Logger logger = LogManager.getLogger(ListHandler.class);

    private static final DateTimeFormatter AFTER_SIX = LegacyDateTimeFormatter.ofPattern(" yyyy");

    private static final DateTimeFormatter BEFORE_SIX = LegacyDateTimeFormatter.ofPattern("HH:mm");

    private static final DateTimeFormatter FULL = LegacyDateTimeFormatter.ofPattern("HH:mm:ss yyyy");

    private static final String[] MONTHS = {"Jan", "Feb", "Mar", "Apr", "May",
            "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};

    private static final DateTimeFormatter MLSTTIME = LegacyDateTimeFormatter.ofPattern("yyyyMMddHHmmss.SSS",
            Locale.getDefault(Locale.Category.FORMAT), ZoneOffset.UTC);
    private static final String NEWLINE = "\r\n";
    private static final String DELIM = " ";
    private static final String PADDING = "          ";

    private final ArrayList<AddListElementsInterface> _listAddons = new ArrayList<>();

    private StandardCommandManager _cManager;

    private ResourceBundle _bundle;

    @Override
    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);
        _cManager = cManager;
        _featReplies = new String[]{
                "MLST type*,x.crc32*,size*,modify*,unix.owner*,unix.group*,x.slaves*,x.xfertime*"
        };
        _bundle = cManager.getResourceBundle();

        // Subscribe to events
        AnnotationProcessor.process(this);

        // Load any additional element providers from plugins
        try {
            Set<Class<? extends AddListElementsInterface>> addListElements = new Reflections("org.drftpd")
                    .getSubTypesOf(AddListElementsInterface.class);
            for (Class<? extends AddListElementsInterface> addListElement : addListElements) {
                AddListElementsInterface listAddon = addListElement.getConstructor().newInstance();
                listAddon.initialize();
                _listAddons.add(listAddon);
            }
        } catch (Exception e) {
            logger.error("Failed to load plugins for org.drftpd.master.commands.list extension point 'AddElements', possibly the " +
                    "org.drftpd.master.commands.list extension point definition has changed in the plugin.xml", e);
        }
    }

    public CommandResponse doLIST(CommandRequest request) throws ImproperUsageException {
        return list(request, true, false, false, false);
    }

    public CommandResponse doSTAT(CommandRequest request) throws ImproperUsageException {
        if (!request.hasArgument()) {
            BaseFtpConnection conn = (BaseFtpConnection) request.getSession();

            Map<String, Object> env = new HashMap<>();

            env.put("ssl.enabled", conn.isSecure() ? "Yes" : "No");
            env.put("user", conn.getUsername());
            env.put("user.ip", conn.getObject(BaseFtpConnection.ADDRESS, null).getHostAddress());
            env.put("user.timeout", conn.getUserNull().getIdleTime());
            env.put("conns", Master.getConnectionManager().getConnections().size()); // TODO sync this.
            env.put("version", GlobalContext.VERSION);

            CommandResponse response = new CommandResponse(211, "End of status");
            response.addComment(conn.jprintf(_bundle, env, "daemon.stat"));

            return response;
        }
        return list(request, false, true, false, false);
    }

    public CommandResponse doMLST(CommandRequest request) throws ImproperUsageException {
        return list(request, false, false, true, false);
    }

    public CommandResponse doMLSD(CommandRequest request) throws ImproperUsageException {
        return list(request, false, false, false, true);
    }

    protected CommandResponse list(CommandRequest request, boolean isList, boolean isStat, boolean isMlst, boolean isMlsd)
            throws ImproperUsageException {
        logger.debug("list called. isList: {}, isStat: {}, isMlst: {}, isMlsd: {}", isList, isStat, isMlst, isMlsd);
        try {
            String directoryName = null;
            String options = "";
            BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
            TransferState ts = conn.getTransferState();

            if (request.hasArgument()) {
                StringBuilder optionsSb = new StringBuilder(4);
                StringTokenizer st = new StringTokenizer(request.getArgument(), " ");

                while (st.hasMoreTokens() && (!isMlst)) {
                    String token = st.nextToken();
                    if (token.charAt(0) == '-') {
                        if (isStat || isList) {
                            if (token.length() > 1) {
                                optionsSb.append(token.substring(1));
                            }
                        } else {
                            throw new ImproperUsageException();
                        }
                    } else {
                        directoryName = token;
                    }
                }
                options = optionsSb.toString();
            }

            boolean fulldate = options.indexOf('T') != -1;

            if (!ts.isPasv() && !ts.isPort() && !isStat && !isMlst) {
                return StandardCommandManager.genericResponse("RESPONSE_503_BAD_SEQUENCE_OF_COMMANDS");
            }

            if (isMlst) {
                if (!request.hasArgument()) {
                    throw new ImproperUsageException();
                }

                String facts;
                try {
                    // a hidden file gets the same reply as a missing one
                    facts = toMLST(Collections.singletonList(conn.getCurrentDirectory().getInodeHandle(request.getArgument(),
                            request.getSession().getUserNull(request.getUser()))));
                } catch (FileNotFoundException e) {
                    return StandardCommandManager.genericResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN");
                }
                conn.printOutput("250- Listing " + request.getArgument() + NEWLINE);
                conn.printOutput(facts);
                return new CommandResponse(250, "End");
            }

            DirectoryHandle directoryFile;
            CommandResponse response = null;
            User user = request.getSession().getUserNull(request.getUser());

            if (directoryName != null) {
                try {
                    directoryFile = conn.getCurrentDirectory().getDirectory(directoryName, user);
                } catch (FileNotFoundException ex) {
                    return StandardCommandManager.genericResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN");
                } catch (ObjectNotValidException e) {
                    return StandardCommandManager.genericResponse("RESPONSE_504_COMMAND_NOT_IMPLEMENTED_FOR_PARM");
                }
            } else {
                directoryFile = conn.getCurrentDirectory();
            }
            OutputStream dataOut = null;
            Socket dataSocket = null;

            if (isStat) {
                response = new CommandResponse(213, "End of STAT");
                conn.printOutput("213-STAT" + NEWLINE);
            } else {
                if (!ts.getSendFilesEncrypted() && GlobalContext.getConfig().checkPermission("denydiruncrypted", conn.getUserNull())) {
                    return new CommandResponse(550, "Secure Listing Required");
                }

                conn.printOutput(new FtpReply(StandardCommandManager.genericResponse("RESPONSE_150_OK")));

                try {
                    dataSocket = ts.getDataSocketForLIST();
                    dataOut = new BufferedOutputStream(dataSocket.getOutputStream());
                } catch (IOException ex) {
                    logger.warn(ex);
                    closeQuietly(dataSocket);
                    return new CommandResponse(425, ex.getMessage());
                }
            }
            ListElementsContainer container = null;
            boolean slavenames = request.getProperties().getProperty("slavenames", "false").equalsIgnoreCase("true");
            try {
                container = listElements(directoryFile, conn, request.getUser(), slavenames);
            } catch (IOException e) {
                logger.error(e);
                closeQuietly(dataSocket);
                return new CommandResponse(450, e.getMessage());
            }

            Set<InodeHandleInterface> entries = Collections.newSetFromMap(new IdentityHashMap<>());
            entries.addAll(container.getElements());

            // execute list addons.
            for (AddListElementsInterface listAddon : _listAddons) {
                container = listAddon.addElements(directoryFile, container);
            }

            try {
                if (isStat) {
                    Writer control = conn.getControlWriter();
                    control.write("total 0" + NEWLINE);
                    control.write(toList(container.getElements(), fulldate, slavenames));
                    return response;
                }
                if (isList) {
                    dataOut.write(encode("total 0" + NEWLINE, true));
                }
                for (InodeHandleInterface inode : container.getElements()) {
                    List<InodeHandleInterface> one = Collections.singletonList(inode);
                    dataOut.write(encode(isList ? toList(one, fulldate, slavenames) : toMLST(one), entries.contains(inode)));
                }
                // flush, then close the socket itself so an SSL data connection sends close_notify
                dataOut.flush();
                SocketCloser.closeGracefully(dataSocket);
                response = StandardCommandManager.genericResponse("RESPONSE_226_CLOSING_DATA_CONNECTION");
                response.addComment(conn.status());
                return response;
            } catch (IOException ex) {
                logger.warn(ex);
                closeQuietly(dataSocket);
                return new CommandResponse(450, ex.getMessage());
            }
        } finally {
            BaseFtpConnection conn = (BaseFtpConnection) request.getSession();
            conn.getTransferState().reset();
        }
    }

    /**
     * The control connection reads and writes names with one byte for each char, so a name typed in UTF-8 is stored as
     * its bytes. The listing has to give those bytes back, or the client gets a name it can't use. The lines of the
     * list addons (status bars) are normal text, and so is a name from a slave that has other characters.
     *
     * @param entry true for a file, directory or link, false for a line of a list addon
     */
    static byte[] encode(String line, boolean entry) {
        boolean bytes = entry && line.chars().allMatch(c -> c <= 0xFF);
        return line.getBytes(bytes ? StandardCharsets.ISO_8859_1 : Charset.defaultCharset());
    }

    private static void closeQuietly(Socket sock) {
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {}
        }
    }

    protected ListElementsContainer listElements(DirectoryHandle dir, Session session, String user, boolean slavenames) throws IOException {
        ListElementsContainer container = new ListElementsContainer(session, user, _cManager);
        ArrayList<InodeHandle> tempFileList = new ArrayList<>(dir.getInodeHandles(session.getUserNull(user)));
        ArrayList<InodeHandleInterface> listFiles = container.getElements();
        ArrayList<String> fileTypes = container.getFileTypes();
        int numOnline = container.getNumOnline();
        int numTotal = container.getNumTotal();

        boolean offlineFilesEnabled = GlobalContext.getConfig().getMainProperties().getProperty("files.offline.enabled", "true").equalsIgnoreCase("true");

        for (InodeHandle element : tempFileList) {
            if (offlineFilesEnabled && element.isFile()) {
                try {
                    if (!((FileHandleInterface) element).isAvailable()) {
                        Map<String, Object> env = new HashMap<>();
                        env.put("ofilename", element.getName());
                        String oFileName = session.jprintf(_bundle, "files.offline.filename", env, user);

                        listFiles.add(new LightRemoteInode(oFileName, element.getUsername(),
                                slavenames ? getSlaveList((FileHandle) element) : element.getGroup(), element.lastModified(), element.getSize()));
                        numTotal++;
                    }
                } catch (IOException e) {
                    //File No Longer Exists - This can happen and is normal
                    // if file is deleted to to bad crc or aborted during the list process
                    // Ignore
                }
                // -OFFLINE and "ONLINE" files will both be present until someone implements
                // a way to reupload OFFLINE files.
                // It could be confusing to the user and/or client if the file doesn't exist, but you can't upload it.
            }

            if (element.isFile()) {
                //else element is a file, and is online
                int typePosition = element.getName().lastIndexOf(".");
                String fileType;
                if (typePosition != -1) {
                    fileType = element.getName().substring(typePosition);
                    if (!fileTypes.contains(fileType)) {
                        fileTypes.add(fileType);
                    }
                }
            }
            numOnline++;
            numTotal++;
            listFiles.add(element);
        }

        container.setNumOnline(numOnline);
        container.setNumTotal(numTotal);
        return container;
    }

    static String toMLST(Collection<? extends InodeHandleInterface> listElements) {
        StringBuilder output = new StringBuilder();

        for (InodeHandleInterface inode : listElements) {
            try {
                StringBuilder line = new StringBuilder();
                if (inode.isLink()) {
                    line.append("type=OS.unix=slink:" + ((LinkHandle) inode).getTargetString() + ";");
                } else if (inode.isFile()) {
                    line.append("type=file;");
                } else if (inode.isDirectory()) {
                    line.append("type=dir;");
                } else {
                    throw new RuntimeException("type");
                }

                FileHandle file = null;
                boolean isFileHandle = false;
                if (inode.isFile() && inode instanceof FileHandle) {
                    file = (FileHandle) inode;
                    isFileHandle = true;
                }

                try {
                    if (isFileHandle && file.getCheckSum() != 0) {
                        line.append("x.crc32=" + Checksum.formatChecksum(file.getCheckSum()) + ";");
                    }
                } catch (NoAvailableSlaveException e) {
                    logger.debug("Unable to fetch checksum for: {}", inode.getPath());
                }

                line.append("size=" + inode.getSize() + ";");
                line.append("modify=" + MLSTTIME.format(Instant.ofEpochMilli(inode.lastModified())) + ";");

                line.append("unix.owner=" + inode.getUsername() + ";");
                line.append("unix.group=" + inode.getGroup() + ";");

                if (isFileHandle) {
                    Iterator<RemoteSlave> iter = file.getSlaves().iterator();
                    line.append("x.slaves=");

                    if (iter.hasNext()) {
                        line.append(iter.next().getName());

                        while (iter.hasNext()) {
                            line.append("," + iter.next().getName());
                        }
                    }

                    line.append(";");
                }

                if (isFileHandle && file.getXfertime() != 0) {
                    line.append("x.xfertime=" + file.getXfertime() + ";");
                }

                line.append(" " + inode.getName());
                line.append(NEWLINE);
                output.append(line.toString());
            } catch (FileNotFoundException e) {
                // entry was deleted whilst listing the dir, it will simply be omitted
            }
        }
        return output.toString();
    }

    private String toList(Collection<InodeHandleInterface> listElements, boolean fulldate, boolean slavenames) {
        StringBuilder output = new StringBuilder();

        for (InodeHandleInterface inode : listElements) {
            try {
                StringBuilder line = new StringBuilder();
                if (inode instanceof FileHandle
                        && !((FileHandle) inode).isAvailable()) {
                    line.append("----------");
                } else {
                    addPermission(inode, line);
                }

                line.append(DELIM);
                line.append((inode.isDirectory() ? "3" : "1"));
                line.append(DELIM);
                line.append(padToLength(inode.getUsername(), 8));
                line.append(DELIM);
                if (inode.isFile() && slavenames && inode instanceof FileHandle) {
                    // Replace group name with a list of all slaves file exist on.
                    line.append(padToLength(getSlaveList((FileHandle) inode), 8));
                } else {
                    line.append(padToLength(inode.getGroup(), 8));
                }
                line.append(DELIM);
                line.append(inode.getSize());
                line.append(DELIM);
                line.append(getUnixDate(inode.lastModified(), fulldate));
                line.append(DELIM);
                line.append(inode.getName());
                if (inode.isLink()) {
                    line.append(DELIM + "->" + DELIM + ((LinkHandle) inode).getTargetString());
                }
                line.append(NEWLINE);
                output.append(line.toString());
            } catch (FileNotFoundException e) {
                // entry was deleted whilst listing the dir, it will simply be omitted
            }
        }
        return output.toString();
    }

    private String getSlaveList(FileHandle file) {
        String slaveList = "";
        try {
            slaveList = StringUtils.join(file.getSlaveNames(), ",");
        } catch (FileNotFoundException e) {
            //File removed
        }
        return slaveList;
    }

    protected void addPermission(InodeHandleInterface inode, StringBuilder output) throws FileNotFoundException {
        if (inode.isLink()) {
            output.append("l");
        } else if (inode.isDirectory()) {
            output.append("d");
        } else {
            output.append("-");
        }
        output.append("rw");
        output.append(inode.isDirectory() ? "x" : "-");

        output.append("rw");
        output.append(inode.isDirectory() ? "x" : "-");

        output.append("rw");
        output.append(inode.isDirectory() ? "x" : "-");
    }

    protected String getUnixDate(long date, boolean fulldate) {
        Instant instant = Instant.ofEpochMilli(date);
        long dateTime = date;

        if (dateTime < 0) {
            return "------------";
        }

        // the day and month use the time zone that is the default right now
        ZonedDateTime zdt = instant.atZone(ZoneId.systemDefault());

        String firstPart = MONTHS[zdt.getMonthValue() - 1] + ' ';

        String dateStr = String.valueOf(zdt.getDayOfMonth());

        if (dateStr.length() == 1) {
            dateStr = ' ' + dateStr;
        }

        firstPart += (dateStr + ' ');

        long nowTime = System.currentTimeMillis();

        if (fulldate) {
            return firstPart + FULL.format(instant);
        } else if (Math.abs(nowTime - dateTime) > (183L * 24L * 60L * 60L * 1000L)) {
            return firstPart + AFTER_SIX.format(instant);
        } else {
            return firstPart + BEFORE_SIX.format(instant);
        }
    }

    protected String padToLength(String value, int length) {
        if (value.length() >= length) {
            return value;
        }

        if (PADDING.length() < length) {
            throw new RuntimeException("padding must be longer than length");
        }

        return PADDING.substring(0, length - value.length()) + value;
    }

    /*
     * Returning a copy of listAddons, so we can't change them.
     */
    public ArrayList<AddListElementsInterface> getAddons() {
        return new ArrayList<>(_listAddons);
    }
}
