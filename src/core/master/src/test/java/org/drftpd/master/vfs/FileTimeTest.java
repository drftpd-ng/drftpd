/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.master.vfs;

import org.drftpd.common.slave.ConnectInfo;
import org.drftpd.common.slave.LightRemoteInode;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.dir.Dir;
import org.drftpd.master.config.PermsOnlyConfigManager;
import org.drftpd.master.network.RemoteTransfer;
import org.drftpd.master.network.Session;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.usermanager.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/** MFMT: the time-val, the filetime and filetimeown lines of perms.conf, what is refused, and FEAT. */
public class FileTimeTest {

    private static final String BASE = "/MFMT";
    private static final String GENERIC_550 =
            "Requested action not taken. File unavailable (e.g., file not found, no access)";

    @TempDir
    File _tmp;

    private Field _configField;
    private Object _previousConfig;
    private File _perms;
    private PermsOnlyConfigManager _config;
    private RemoteSlave _slave;
    private boolean _online;

    private static class UserSession extends Session {
        @Override
        public User getUserNull(String user) {
            return new DummyUser(user);
        }

        @Override
        public boolean isSecure() {
            return true;
        }

        @Override
        public void printOutput(Object o) {
        }

        @Override
        public void printOutput(int code, Object o) {
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        _slave = new RemoteSlave("slave1") {
            @Override
            public String getPASVIP() {
                return "127.0.0.1";
            }

            @Override
            public boolean isOnline() {
                return _online;
            }
        };
        DummyGlobalContext gctx = new DummyGlobalContext();
        gctx.setSlaveManager(new DummySlaveManager() {
            @Override
            public RemoteSlave getRemoteSlave(String name) {
                return _slave;
            }

            @Override
            public void deleteOnAllSlaves(DirectoryHandle directory) {
            }
        });
        _perms = new File(_tmp, "perms.conf");
        _configField = GlobalContext.class.getDeclaredField("_config");
        _configField.setAccessible(true);
        _previousConfig = _configField.get(gctx);
        _config = new PermsOnlyConfigManager(_perms);
        _configField.set(gctx, _config);
        perms("filetimeown * *");

        deleteBase();
        DirectoryHandle base = new DirectoryHandle("/").createDirectoryUnchecked(BASE.substring(1), "drftpd", "drftpd");
        base.createDirectoryUnchecked("dir", "joe", "drftpd");
        base.createDirectoryUnchecked("secret", "joe", "drftpd").createFileUnchecked("s.nfo", "joe", "drftpd", _slave);
        base.createFileUnchecked("my file.nfo", "joe", "drftpd", _slave);
        base.createFileUnchecked("other.nfo", "bob", "drftpd", _slave);
        base.createLinkUnchecked("link", BASE + "/my file.nfo", "joe", "drftpd");
    }

    @AfterEach
    void tearDown() throws Exception {
        deleteBase();
        _configField.set(GlobalContext.getGlobalContext(), _previousConfig);
    }

    private static void deleteBase() {
        try {
            new DirectoryHandle("/").getInodeHandleUnchecked(BASE.substring(1)).deleteUnchecked();
        } catch (FileNotFoundException ignored) {
        }
    }

    /** Writes perms.conf and loads it the way SITE RELOAD does. */
    private void perms(String... lines) throws Exception {
        Files.writeString(_perms.toPath(), String.join("\n", lines) + "\nprivpath " + BASE + "/secret/ =siteop\n");
        _config.reload();
    }

    private static CommandResponse run(String command, String argument) {
        CommandRequest request = new CommandRequest(command, argument, new DirectoryHandle(BASE), "joe",
                new UserSession(), new Properties());
        return command.equals("MDTM") ? new Dir().doMDTM(request) : new Dir().doMFMT(request);
    }

    private static void assertReply(int code, String message, String argument) {
        CommandResponse response = run("MFMT", argument);
        assertEquals(code, response.getCode(), argument);
        assertEquals(message, response.getMessage(), argument);
    }

    private static long time(String name) throws FileNotFoundException {
        return new DirectoryHandle(BASE).getInodeHandleUnchecked(name).lastModified();
    }

    private static String timeVal(long millis) {
        return DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)
                .format(Instant.ofEpochMilli(millis));
    }

    private static String[] feat(String method) {
        Dir dir = new Dir();
        dir.initialize(method, "test", null);
        return dir.getFeatReplies();
    }

    @Test
    public void setsTheTimeInUtc() throws Exception {
        assertReply(213, "Modify=20200229123456; my file.nfo", "20200229123456 my file.nfo");
        assertEquals(Instant.parse("2020-02-29T12:34:56Z").toEpochMilli(), time("my file.nfo"));
        assertReply(213, "Modify=19700101000000; " + BASE + "/my file.nfo", "19700101000000 " + BASE + "/my file.nfo");
        assertEquals(0L, time("my file.nfo"));
    }

    @Test
    public void aFractionIsKeptInMilliseconds() throws Exception {
        long second = Instant.parse("2020-01-02T03:04:05Z").toEpochMilli();
        for (String[] fraction : new String[][]{{"5", "500"}, {"07", "70"}, {"123", "123"}, {"9999999999999", "999"}}) {
            assertReply(213, "Modify=20200102030405; my file.nfo", "20200102030405." + fraction[0] + " my file.nfo");
            assertEquals(second + Long.parseLong(fraction[1]), time("my file.nfo"), fraction[0]);
        }
    }

    @Test
    public void bytesOfAnAccentInTheNameAreNoLineEnd() {
        // the second byte of a UTF-8 name, as read from the control connection: the file is looked up (and missing)
        assertReply(550, GENERIC_550, "20200102030405 \u00c3\u0085.nfo");
    }

    @Test
    public void badTimesAndSyntaxAreRefused() throws Exception {
        long before = time("my file.nfo");
        for (String argument : new String[]{null, "", "my file.nfo", "20200102030405", "20200102030405 ",
                "2020010203040 my file.nfo", "202001020304055 my file.nfo", "20200102030405. my file.nfo",
                "20200102030405.1x my file.nfo", "+2020010203040 my file.nfo", " 20200102030405 my file.nfo",
                "20201301000000 my file.nfo", "20200001000000 my file.nfo", "20200230000000 my file.nfo",
                "20210229000000 my file.nfo", "20200100000000 my file.nfo", "20200101240000 my file.nfo",
                "20200101006000 my file.nfo", "20200101000060 my file.nfo",
                "\u0662\u0660\u0662\u0660\u0660\u0661\u0660\u0662\u0660\u0663\u0660\u0664\u0660\u0665 my file.nfo"}) {
            assertReply(501, "Syntax error in parameters or arguments", argument);
        }
        assertEquals(before, time("my file.nfo"));
    }

    @Test
    public void timesOutOfRangeAreRefused() throws Exception {
        long before = time("my file.nfo");
        assertReply(550, "The time is before 1970", "19691231235959.999 my file.nfo");
        assertReply(550, "The time is before 1970", "00000101000000 my file.nfo");
        assertReply(550, "The time is in the future", "99991231235959 my file.nfo");
        long now = System.currentTimeMillis();
        assertReply(550, "The time is in the future", timeVal(now + 7 * 60_000L) + " my file.nfo");
        assertEquals(before, time("my file.nfo"));
        // the clock of the client is a little ahead
        assertEquals(213, run("MFMT", timeVal(now + 3 * 60_000L) + " my file.nfo").getCode());
    }

    @Test
    public void nobodyMayWithoutALine() throws Exception {
        perms("rename * *", "renameown * *", "upload * *");
        long before = time("my file.nfo");
        assertReply(530, "Access denied", "20200102030405 my file.nfo");
        assertReply(530, "Access denied", "20200102030405 other.nfo");
        assertEquals(before, time("my file.nfo"));
    }

    @Test
    public void ownAndOtherFilesHaveTheirOwnLine() throws Exception {
        assertReply(530, "Access denied", "20200102030405 other.nfo");
        assertEquals(213, run("MFMT", "20200102030405 my file.nfo").getCode());

        perms("filetime * *");
        // filetimeown decides for the user's own files, as renameown does
        assertReply(530, "Access denied", "20200102030405 my file.nfo");
        assertEquals(213, run("MFMT", "20200102030405 other.nfo").getCode());
    }

    @Test
    public void regexLinesAndDenyReasonsWork() throws Exception {
        perms("filetimeownex \\.nfo$ !* reason=\"not for nfo files\"", "filetimeown * *", "filetimeex /other\\. *");
        assertReply(530, "Access denied: not for nfo files", "20200102030405 my file.nfo");
        assertEquals(213, run("MFMT", "20200102030405 other.nfo").getCode());
    }

    @Test
    public void aHiddenFileLooksLikeAMissingOne() throws Exception {
        for (String path : new String[]{"secret/s.nfo", "secret/none.nfo", "none.nfo", "secret", "none/none.nfo"}) {
            assertReply(550, GENERIC_550, "20200102030405 " + path);
            CommandResponse mdtm = run("MDTM", path);
            assertEquals(550, mdtm.getCode(), path);
            assertEquals(GENERIC_550, mdtm.getMessage(), path);
        }
        // the handle checks it too
        assertThrows(FileNotFoundException.class,
                () -> new FileHandle(BASE + "/secret/s.nfo").checkFileTimePermission(new DummyUser("joe")));
    }

    @Test
    public void directoriesAndLinksAreRefused() throws Exception {
        long dir = time("dir");
        long file = time("my file.nfo");
        assertReply(550, "Only the time of a file can be changed", "20200102030405 dir");
        assertReply(550, "Only the time of a file can be changed", "20200102030405 link");
        assertReply(550, "Only the time of a file can be changed", "20200102030405 /");
        assertEquals(dir, time("dir"));
        assertEquals(file, time("my file.nfo"));
    }

    @Test
    public void aFileThatIsBeingUploadedIsRefused() throws Exception {
        VirtualFileSystemFile inode = new FileHandle(BASE + "/my file.nfo").getInode();
        TransferIndex index = new TransferIndex(1);
        RemoteTransfer upload = new RemoteTransfer(
                new ConnectInfo(5000, index, new TransferStatus(0, 0, 0, false, index)), _slave);
        inode.addUpload(upload);
        _online = true;
        long before = time("my file.nfo");
        assertReply(550, "The file is being uploaded", "20200102030405 my file.nfo");
        assertEquals(before, time("my file.nfo"));

        upload.updateTransferStatus(new TransferStatus(1, 1, 0, true, index));
        assertEquals(213, run("MFMT", "20200102030405 my file.nfo").getCode());
        _online = false;
    }

    @Test
    public void aRemergeKeepsTheTime() throws Exception {
        assertEquals(213, run("MFMT", "20200102030405 my file.nfo").getCode());
        long changed = time("my file.nfo");
        long size = new FileHandle(BASE + "/my file.nfo").getSize();
        new DirectoryHandle(BASE).remerge(List.of(new LightRemoteInode("my file.nfo", 1_000_000_000_000L, size)),
                _slave, 1_000_000_000_000L);
        assertEquals(changed, time("my file.nfo"));
    }

    @Test
    public void theUploadTimeAndTheAgeOfTheDirectoryStay() throws Exception {
        DirectoryHandle base = new DirectoryHandle(BASE);
        FileHandle file = base.getFileUnchecked("my file.nfo");
        long uploaded = file.uploadTime();
        long created = base.creationTime();
        assertEquals(213, run("MFMT", "20010101000000 my file.nfo").getCode());
        assertTrue(file.lastModified() < uploaded);
        assertEquals(uploaded, file.uploadTime());
        // an upload of long ago does not count as one of today when its time is set to now
        file.getInode().setCreationTime(1_000_000_000_000L);
        file.setXfertime(5_000L);
        file.setLastModified(System.currentTimeMillis());
        assertEquals(1_000_000_005_000L, file.uploadTime());
        file.getInode().setCreationTime(uploaded);
        file.setXfertime(0L);

        file.renameToUnchecked(base.getNonExistentFileHandle("moved.nfo"));
        assertEquals(created, base.creationTime());
        DirectoryHandle dir = base.getDirectoryUnchecked("dir");
        long dirCreated = dir.creationTime();
        base.getFileUnchecked("moved.nfo").renameToUnchecked(dir.getNonExistentFileHandle("moved.nfo"));
        assertTrue(dir.creationTime() >= Math.min(dirCreated, uploaded), "the directory looks older than the upload");
        assertEquals(uploaded, dir.getFileUnchecked("moved.nfo").uploadTime());
    }

    @Test
    public void featFollowsPermsConf() throws Exception {
        assertArrayEquals(new String[]{"MFMT"}, feat("doMFMT"));
        assertNull(feat("doMKD"));

        Dir mfmt = new Dir();
        mfmt.initialize("doMFMT", "test", null);
        perms("renameown * *");
        assertNull(mfmt.getFeatReplies());
        perms("filetime * =siteop");
        assertArrayEquals(new String[]{"MFMT"}, mfmt.getFeatReplies());
        perms("filetimeownex .* =siteop");
        assertArrayEquals(new String[]{"MFMT"}, mfmt.getFeatReplies());
    }

    @Test
    public void theShippedFilesHaveTheEntryButAllowNobody() throws Exception {
        File config = new File("src/main/resources/master/config");
        String core = Files.readString(new File(config, "commands/ftp/core.conf.dist").toPath()).replace("\r", "");
        assertTrue(core.contains("\nMFMT {\nplugin org.drftpd.master.commands.dir\nclass Dir\nmethod doMFMT\nperms *\n}\n"));

        String dist = Files.readString(new File(config, "perms.conf.dist").toPath());
        perms(dist);
        assertNull(feat("doMFMT"));
        perms(dist.replace("#filetime", "filetime"));
        assertArrayEquals(new String[]{"MFMT"}, feat("doMFMT"));
    }
}
