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
package org.drftpd.master.vfs;

import org.apache.commons.io.FileUtils;
import org.drftpd.common.slave.ConnectInfo;
import org.drftpd.common.slave.LightRemoteInode;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.master.network.RemoteTransfer;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The remerge removes a slave from what its directory listing does not contain, but a listing taken before an
 * upload must not remove the slave from that upload (instant remerge: the slave is online while it remerges).
 */
public class DirectoryHandleRemergeTest {

    private static final long LONG_AGO = 1_000_000_000_000L; // 2001, well before any remerge of these tests

    private static VirtualFileSystem vfs;

    @BeforeAll
    static void setUp() {
        vfs = VirtualFileSystem.getVirtualFileSystem();
    }

    @BeforeEach
    void setUpSlaveManager() {
        new DummyGlobalContext().setSlaveManager(new NamedSlaveManager());
    }

    @AfterAll
    static void tearDown() throws Exception {
        for (String file : vfs.getRoot().getInodeNames()) {
            vfs.getRoot().getInodeByName(file).delete();
        }
        FileUtils.deleteDirectory(new File("userdata"));
    }

    /** Knows every slave name it is asked for; deleting a directory on the slaves does nothing. */
    static class NamedSlaveManager extends DummySlaveManager {
        private final Map<String, RemoteSlave> _slaves = new ConcurrentHashMap<>();

        @Override
        public RemoteSlave getRemoteSlave(String name) {
            return _slaves.computeIfAbsent(name, RemoteSlave::new);
        }

        @Override
        public void deleteOnAllSlaves(DirectoryHandle directory) {
        }
    }

    /** A slave that is online for the transfers of these tests, without a connection. */
    static class OnlineSlave extends RemoteSlave {
        OnlineSlave(String name) {
            super(name);
        }

        @Override
        public boolean isOnline() {
            return true;
        }

        @Override
        public synchronized String getPASVIP() {
            return "127.0.0.1";
        }
    }

    private static VirtualFileSystemDirectory createDir(VirtualFileSystemDirectory parent, String name)
            throws Exception {
        parent.createDirectory(name, "drftpd", "drftpd");
        return (VirtualFileSystemDirectory) parent.getInodeByName(name);
    }

    private static VirtualFileSystemFile createFile(VirtualFileSystemDirectory dir, String name, long size,
                                                    String... slaves) throws Exception {
        dir.createFile(name, "drftpd", "drftpd", slaves[0], 0L, false, size);
        VirtualFileSystemFile file = (VirtualFileSystemFile) dir.getInodeByName(name);
        for (int i = 1; i < slaves.length; i++) {
            file.addSlave(slaves[i]);
        }
        return file;
    }

    private static void makeOld(VirtualFileSystemInode inode) {
        inode.setLastModified(LONG_AGO);
        inode.setCreationTime(LONG_AGO);
    }

    private static Set<String> slavesOf(String path) throws Exception {
        return new FileHandle(path).getSlaves().stream().map(RemoteSlave::getName).collect(Collectors.toSet());
    }

    private static boolean exists(String path) {
        return new FileHandle(path).exists();
    }

    private static void remerge(String dirPath, RemoteSlave slave, LightRemoteInode... listing) throws Exception {
        List<LightRemoteInode> files = new ArrayList<>(List.of(listing));
        new DirectoryHandle(dirPath).remerge(files, slave, LONG_AGO);
    }

    @Test
    public void testFileUploadedDuringRemergeKeepsItsSlave() throws Exception {
        RemoteSlave slave = new RemoteSlave("upA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeUpload");
        makeOld(dir);
        slave.setRemerging(true);
        // uploaded after the remerge started, so after the slave listed the directory
        createFile(dir, "new.rar", 100L, "upA");
        VirtualFileSystemDirectory newDir = createDir(dir, "NewRelease");
        createFile(newDir, "a.rar", 100L, "upA");
        // an older directory the slave did not have before, which got an upload during the remerge
        VirtualFileSystemDirectory oldDir = createDir(dir, "OldRelease");
        createFile(oldDir, "old.nfo", 10L, "upA", "upB");
        makeOld((VirtualFileSystemInode) oldDir.getInodeByName("old.nfo"));
        makeOld(oldDir);
        createFile(oldDir, "b.rar", 100L, "upA");

        // the listing was taken before the uploads: it has none of them
        remerge("/RemergeUpload", slave);

        assertEquals(Set.of("upA"), slavesOf("/RemergeUpload/new.rar"));
        assertEquals(Set.of("upA"), slavesOf("/RemergeUpload/NewRelease/a.rar"));
        assertEquals(Set.of("upA"), slavesOf("/RemergeUpload/OldRelease/b.rar"));
        // the old file in that directory is still reconciled
        assertEquals(Set.of("upB"), slavesOf("/RemergeUpload/OldRelease/old.nfo"));
    }

    @Test
    public void testFileModifiedDuringRemergeKeepsItsSlave() throws Exception {
        RemoteSlave slave = new RemoteSlave("modA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeModified");
        VirtualFileSystemFile file = createFile(dir, "resumed.rar", 100L, "modA", "modB");
        makeOld(file);
        makeOld(dir);
        slave.setRemerging(true);
        file.setLastModified(System.currentTimeMillis());

        remerge("/RemergeModified", slave);

        assertEquals(Set.of("modA", "modB"), slavesOf("/RemergeModified/resumed.rar"));
    }

    /** Characterization: what the old code did for files untouched since before the remerge. */
    @Test
    public void testOldFileAbsentOnSlaveIsStillStripped() throws Exception {
        RemoteSlave slave = new RemoteSlave("oldA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeOld");
        makeOld(createFile(dir, "aaa.rar", 100L, "oldA", "oldB")); // before the listed file: compare > 0
        makeOld(createFile(dir, "listed.rar", 100L, "oldB"));
        makeOld(createFile(dir, "only.rar", 100L, "oldA"));        // after the listing: source list is out
        makeOld(createFile(dir, "zzz.rar", 100L, "oldA", "oldB"));
        VirtualFileSystemDirectory sub = createDir(dir, "OldSub");
        makeOld(createFile(sub, "s.rar", 100L, "oldA"));
        makeOld(sub);
        makeOld(dir);
        slave.setRemerging(true);

        remerge("/RemergeOld", slave, new LightRemoteInode("listed.rar", LONG_AGO, 100L));

        assertEquals(Set.of("oldB"), slavesOf("/RemergeOld/aaa.rar"));
        assertEquals(Set.of("oldA", "oldB"), slavesOf("/RemergeOld/listed.rar"));
        assertFalse(exists("/RemergeOld/only.rar"), "a file left without a slave is deleted, as before");
        assertEquals(Set.of("oldB"), slavesOf("/RemergeOld/zzz.rar"));
        assertFalse(new DirectoryHandle("/RemergeOld/OldSub").exists(),
                "a directory emptied by the remerge is deleted, as before");
    }

    /** Characterization: a slave that never remerged has no start time, every unlisted inode loses it. */
    @Test
    public void testWithoutRemergeStartTimeNewFilesAreStripped() throws Exception {
        RemoteSlave slave = new RemoteSlave("noStartA");
        assertEquals(0L, slave.getRemergeStartedAt());
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeNoStart");
        createFile(dir, "new.rar", 100L, "noStartA", "noStartB");

        remerge("/RemergeNoStart", slave);

        assertEquals(Set.of("noStartB"), slavesOf("/RemergeNoStart/new.rar"));
    }

    @Test
    public void testActiveTransferKeepsItsSlave() throws Exception {
        OnlineSlave slave = new OnlineSlave("xferA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeTransfer");
        VirtualFileSystemFile running = createFile(dir, "running.rar", 100L, "xferA", "xferB");
        VirtualFileSystemFile done = createFile(dir, "done.rar", 100L, "xferA", "xferB");
        makeOld(running);
        makeOld(done);
        makeOld(dir);
        running.addUpload(transfer(slave, false));
        done.addUpload(transfer(slave, true));
        slave.setRemerging(true);

        remerge("/RemergeTransfer", slave);

        assertEquals(Set.of("xferA", "xferB"), slavesOf("/RemergeTransfer/running.rar"));
        assertEquals(Set.of("xferB"), slavesOf("/RemergeTransfer/done.rar"), "a finished transfer protects nothing");
    }

    /** A listing taken during the upload has another size: not a collision, the slave stays on the file. */
    @Test
    public void testSizeOfUploadInProgressIsNotACollision() throws Exception {
        RemoteSlave slave = new RemoteSlave("sizeA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeSize");
        makeOld(dir);
        slave.setRemerging(true);
        createFile(dir, "growing.rar", 100L, "sizeA", "sizeB");

        // before the fix this went to the collision handling, which removes the slave and deletes or renames the
        // slave's copy
        remerge("/RemergeSize", slave, new LightRemoteInode("growing.rar", LONG_AGO, 40L));

        assertEquals(Set.of("sizeA", "sizeB"), slavesOf("/RemergeSize/growing.rar"));
        assertEquals(100L, new FileHandle("/RemergeSize/growing.rar").getSize());
    }

    @Test
    public void testRemergeStartTime() throws Exception {
        RemoteSlave slave = new RemoteSlave("startTime");
        assertEquals(0L, slave.getRemergeStartedAt());
        long before = System.currentTimeMillis();
        slave.setRemerging(true);
        long startedAt = slave.getRemergeStartedAt();
        assertTrue(startedAt >= before);
        // kept after the end: listings of that remerge may still be queued
        slave.setRemerging(false);
        assertEquals(startedAt, slave.getRemergeStartedAt());
    }

    private static RemoteTransfer transfer(RemoteSlave slave, boolean finished) throws Exception {
        TransferIndex index = new TransferIndex(1);
        return new RemoteTransfer(new ConnectInfo(1, index, new TransferStatus(0L, 0L, 0L, finished, index)), slave);
    }
}
