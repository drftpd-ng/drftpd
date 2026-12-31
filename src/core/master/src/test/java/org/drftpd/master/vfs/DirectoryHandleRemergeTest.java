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
import org.drftpd.master.GlobalContext;
import org.drftpd.master.network.RemoteTransfer;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummySlaveManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileNotFoundException;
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
        // the remerges opened by other tests are over
        RemergeWindows.closeAll();
    }

    @AfterAll
    static void tearDown() throws Exception {
        for (String file : vfs.getRoot().getInodeNames()) {
            vfs.getRoot().getInodeByName(file).delete();
        }
        FileUtils.deleteDirectory(new File("userdata"));
    }

    /** Knows every slave name it is asked for; deleting a directory or renaming a file on the slaves does nothing. */
    static class NamedSlaveManager extends DummySlaveManager {
        private final Map<String, RemoteSlave> _slaves = new ConcurrentHashMap<>();

        @Override
        public RemoteSlave getRemoteSlave(String name) {
            return _slaves.computeIfAbsent(name, slaveName -> new RemoteSlave(slaveName) {
                @Override
                public void simpleRename(String from, String toDirPath, String toName) {
                }
            });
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

    /** Records the collisions instead of deleting the slave's copy. */
    static class CollisionRecorder extends DirectoryHandle {
        final List<String> collisions = new ArrayList<>();

        CollisionRecorder(String path) {
            super(path);
        }

        @Override
        public boolean collisionhandle() {
            return true;
        }

        @Override
        public void collisionHandler(LightRemoteInode lrf, RemoteSlave rslave) {
            collisions.add(lrf.getName() + "@" + rslave.getName());
        }
    }

    private static List<String> remergeCollisions(String dirPath, RemoteSlave slave, LightRemoteInode... listing)
            throws Exception {
        CollisionRecorder dir = new CollisionRecorder(dirPath);
        dir.remerge(new ArrayList<>(List.of(listing)), slave, LONG_AGO);
        return dir.collisions;
    }

    /** Waits until the master clock moved past the given time. */
    private static void clockPast(long time) {
        while (System.currentTimeMillis() <= time) {
            Thread.onSpinWait();
        }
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
    public void testFileUploadedToTheSlaveDuringRemergeKeepsItsSlave() throws Exception {
        OnlineSlave slave = new OnlineSlave("modA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeModified");
        VirtualFileSystemFile file = createFile(dir, "resumed.rar", 100L, "modA", "modB");
        makeOld(file);
        makeOld(dir);
        RemoteTransfer upload = transfer(slave, false);
        file.addUpload(upload);
        slave.setRemerging(true);
        clockPast(slave.getRemergeStartedAt());
        file.removeUpload(upload); // the upload ends after the remerge started

        remerge("/RemergeModified", slave);

        assertEquals(Set.of("modA", "modB"), slavesOf("/RemergeModified/resumed.rar"));
    }

    @Test
    public void testUploadEndedBeforeRemergeOrOnAnotherSlaveDoesNotKeepTheSlave() throws Exception {
        OnlineSlave slave = new OnlineSlave("endA");
        OnlineSlave other = new OnlineSlave("endB");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeUploadEnded");
        VirtualFileSystemFile before = createFile(dir, "before.rar", 100L, "endA", "endB");
        VirtualFileSystemFile elsewhere = createFile(dir, "elsewhere.rar", 100L, "endA", "endB");
        makeOld(before);
        makeOld(elsewhere);
        makeOld(dir);
        RemoteTransfer early = transfer(slave, false);
        before.addUpload(early);
        before.removeUpload(early);
        clockPast(System.currentTimeMillis());
        slave.setRemerging(true);
        RemoteTransfer onOther = transfer(other, false);
        elsewhere.addUpload(onOther);
        elsewhere.removeUpload(onOther);

        remerge("/RemergeUploadEnded", slave);

        assertEquals(Set.of("endB"), slavesOf("/RemergeUploadEnded/before.rar"));
        assertEquals(Set.of("endB"), slavesOf("/RemergeUploadEnded/elsewhere.rar"));
    }

    /** Times that can come from the slave's clock, or lie in the future, must not keep the slave forever. */
    @Test
    public void testFutureTimesDoNotKeepTheSlave() throws Exception {
        RemoteSlave slave = new RemoteSlave("futA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeFuture");
        VirtualFileSystemFile modified = createFile(dir, "modified.rar", 100L, "futA", "futB");
        VirtualFileSystemFile created = createFile(dir, "created.rar", 100L, "futA", "futB");
        makeOld(modified);
        makeOld(created);
        makeOld(dir);
        long future = System.currentTimeMillis() + 10L * 365 * 24 * 3600 * 1000; // ten years ahead
        modified.setLastModified(future);
        created.setCreationTime(future);
        slave.setRemerging(true);

        remerge("/RemergeFuture", slave);

        assertEquals(Set.of("futB"), slavesOf("/RemergeFuture/modified.rar"));
        assertEquals(Set.of("futB"), slavesOf("/RemergeFuture/created.rar"));
    }

    /** A file the slave lost keeps losing it while it is transferred from or to another slave, or downloaded. */
    @Test
    public void testOnlyAnUploadToTheSlaveKeepsIt() throws Exception {
        RemoteSlave slave = new RemoteSlave("otherA");
        OnlineSlave other = new OnlineSlave("otherB");
        OnlineSlave self = new OnlineSlave("otherA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeOtherTransfer");
        VirtualFileSystemFile downloaded = createFile(dir, "downloaded.rar", 100L, "otherA", "otherB");
        VirtualFileSystemFile uploaded = createFile(dir, "uploaded.rar", 100L, "otherA", "otherB");
        VirtualFileSystemFile served = createFile(dir, "served.rar", 100L, "otherA", "otherB");
        makeOld(downloaded);
        makeOld(uploaded);
        makeOld(served);
        makeOld(dir);
        downloaded.addDownload(transfer(other, false));
        uploaded.addUpload(transfer(other, false));
        served.addDownload(transfer(self, false));
        slave.setRemerging(true);

        remerge("/RemergeOtherTransfer", slave);

        assertEquals(Set.of("otherB"), slavesOf("/RemergeOtherTransfer/downloaded.rar"));
        assertEquals(Set.of("otherB"), slavesOf("/RemergeOtherTransfer/uploaded.rar"));
        assertEquals(Set.of("otherB"), slavesOf("/RemergeOtherTransfer/served.rar"));
    }

    /** Characterization: another size with a download running on another slave is still a collision. */
    @Test
    public void testSizeMismatchWithDownloadOnAnotherSlaveIsACollision() throws Exception {
        RemoteSlave slave = new RemoteSlave("sizeDlA");
        OnlineSlave other = new OnlineSlave("sizeDlB");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeSizeDownload");
        VirtualFileSystemFile file = createFile(dir, "x.rar", 100L, "sizeDlA", "sizeDlB");
        makeOld(file);
        makeOld(dir);
        file.addDownload(transfer(other, false));
        slave.setRemerging(true);

        List<String> collisions = remergeCollisions("/RemergeSizeDownload", slave,
                new LightRemoteInode("x.rar", LONG_AGO, 40L));

        assertEquals(Set.of("sizeDlB"), slavesOf("/RemergeSizeDownload/x.rar"));
        assertEquals(List.of("x.rar@sizeDlA"), collisions);
    }

    /**
     * Characterization: a file uploaded to another slave during the remerge, of which this slave has an older copy
     * of another size, is a real collision.
     */
    @Test
    public void testSizeMismatchOnFileNotOnTheSlaveIsACollision() throws Exception {
        RemoteSlave slave = new RemoteSlave("collA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeCollision");
        makeOld(dir);
        slave.setRemerging(true);
        createFile(dir, "x.rar", 100L, "collB"); // uploaded to the other slave after the remerge started

        List<String> collisions = remergeCollisions("/RemergeCollision", slave,
                new LightRemoteInode("x.rar", LONG_AGO, 40L));

        assertEquals(Set.of("collB"), slavesOf("/RemergeCollision/x.rar"));
        assertEquals(List.of("x.rar@collA"), collisions);
    }

    /**
     * A directory created after the remerge started keeps the slave on its whole subtree: a directory pre'd during
     * the remerge gets a new creation time while its files keep theirs, and the slave's listing of its new parent
     * may predate the move.
     */
    @Test
    public void testDirectoryCreatedDuringRemergeKeepsItsSubtree() throws Exception {
        RemoteSlave slave = new RemoteSlave("preA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergePre");
        VirtualFileSystemDirectory release = createDir(dir, "Release");
        makeOld(createFile(release, "a.rar", 100L, "preA"));
        makeOld(release);
        makeOld(dir);
        slave.setRemerging(true);
        release.setCreationTime(System.currentTimeMillis()); // what a pre does to the release directory

        remerge("/RemergePre", slave);

        assertEquals(Set.of("preA"), slavesOf("/RemergePre/Release/a.rar"));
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

    /**
     * The slave is the file's only slave and listed it in the middle of an upload to it: the partial size of the
     * stale listing must not overwrite the size the upload set, nor the size of an upload still running.
     */
    @Test
    public void testSoleSlaveListingDuringUploadKeepsTheSize() throws Exception {
        OnlineSlave slave = new OnlineSlave("soleA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeSole");
        VirtualFileSystemFile ended = createFile(dir, "ended.rar", 100L, "soleA");
        VirtualFileSystemFile running = createFile(dir, "running.rar", 100L, "soleA");
        makeOld(ended);
        makeOld(running);
        makeOld(dir);
        RemoteTransfer upload = transfer(slave, false);
        ended.addUpload(upload);
        running.addUpload(transfer(slave, false));
        slave.setRemerging(true);
        clockPast(slave.getRemergeStartedAt());
        ended.removeUpload(upload); // STOR ended and set the full size after the slave listed the directory

        remerge("/RemergeSole", slave, new LightRemoteInode("ended.rar", LONG_AGO, 40L),
                new LightRemoteInode("running.rar", LONG_AGO, 40L));

        assertEquals(100L, new FileHandle("/RemergeSole/ended.rar").getSize());
        assertEquals(Set.of("soleA"), slavesOf("/RemergeSole/ended.rar"));
        assertEquals(100L, new FileHandle("/RemergeSole/running.rar").getSize());
        assertEquals(Set.of("soleA"), slavesOf("/RemergeSole/running.rar"));
    }

    /** Characterization: the only slave of an untouched file lists another size, the VFS takes it, as before. */
    @Test
    public void testSoleSlaveSizeChangeWithoutUploadIsTaken() throws Exception {
        RemoteSlave slave = new RemoteSlave("sizeOnlyA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeSoleSize");
        makeOld(createFile(dir, "x.rar", 100L, "sizeOnlyA"));
        makeOld(dir);
        slave.setRemerging(true);

        List<String> collisions = remergeCollisions("/RemergeSoleSize", slave,
                new LightRemoteInode("x.rar", LONG_AGO, 40L));

        assertEquals(40L, new FileHandle("/RemergeSoleSize/x.rar").getSize());
        assertEquals(Set.of("sizeOnlyA"), slavesOf("/RemergeSoleSize/x.rar"));
        assertEquals(List.of(), collisions);
    }

    /** Characterization: a listed file of the same size gets the slave added, as before. */
    @Test
    public void testSameSizeAddsTheSlave() throws Exception {
        RemoteSlave slave = new RemoteSlave("sameA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeSame");
        makeOld(createFile(dir, "x.rar", 100L, "sameB"));
        makeOld(dir);
        slave.setRemerging(true);

        List<String> collisions = remergeCollisions("/RemergeSame", slave,
                new LightRemoteInode("x.rar", LONG_AGO, 100L));

        assertEquals(Set.of("sameA", "sameB"), slavesOf("/RemergeSame/x.rar"));
        assertEquals(100L, new FileHandle("/RemergeSame/x.rar").getSize());
        assertEquals(List.of(), collisions);
    }

    /** Characterization: a directory created just before the remerge started and emptied by it is deleted. */
    @Test
    public void testRecentDirectoryEmptiedByRemergeIsDeleted() throws Exception {
        RemoteSlave slave = new RemoteSlave("emptyA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeEmptied");
        makeOld(dir);
        VirtualFileSystemDirectory sub = createDir(dir, "Recent");
        createFile(sub, "a.rar", 100L, "emptyA");
        clockPast(System.currentTimeMillis());
        slave.setRemerging(true);

        remerge("/RemergeEmptied", slave);

        assertFalse(exists("/RemergeEmptied/Recent/a.rar"));
        assertFalse(new DirectoryHandle("/RemergeEmptied/Recent").exists());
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

    /**
     * RNFR/RNTO during the remerge: the slave's listing of the new parent predates the rename, it must not remove
     * the slave from the renamed file (here its only slave, so the file would leave the VFS), and its listing of the
     * old parent must not bring the old name back.
     */
    @Test
    public void testFileRenamedDuringRemergeKeepsItsSlave() throws Exception {
        RemoteSlave slave = new RemoteSlave("rnA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeRename");
        VirtualFileSystemDirectory from = createDir(dir, "From");
        VirtualFileSystemDirectory to = createDir(dir, "To");
        VirtualFileSystemFile file = createFile(from, "a.rar", 100L, "rnA");
        makeOld(file);
        makeOld(from);
        makeOld(to);
        makeOld(dir);
        slave.setRemerging(true);
        file.rename("/RemergeRename/To/b.rar");

        // both listings were taken before the rename
        remerge("/RemergeRename/To", slave);
        remerge("/RemergeRename/From", slave, new LightRemoteInode("a.rar", LONG_AGO, 100L));

        assertEquals(Set.of("rnA"), slavesOf("/RemergeRename/To/b.rar"));
        assertFalse(exists("/RemergeRename/From/a.rar"), "the old name came back from the stale listing");
    }

    /**
     * A directory moved during the remerge keeps its subtree, like a new directory, and the stale listings of its
     * old path (its own, and the directory entry in its old parent's) do not create it again.
     */
    @Test
    public void testDirectoryMovedDuringRemergeKeepsItsSubtree() throws Exception {
        RemoteSlave slave = new RemoteSlave("mvA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeMoveDir");
        VirtualFileSystemDirectory incoming = createDir(dir, "Incoming");
        VirtualFileSystemDirectory archive = createDir(dir, "Archive");
        VirtualFileSystemDirectory release = createDir(incoming, "Rel");
        makeOld(createFile(release, "a.rar", 100L, "mvA"));
        makeOld(release);
        makeOld(incoming);
        makeOld(archive);
        makeOld(dir);
        slave.setRemerging(true);
        release.rename("/RemergeMoveDir/Archive/Rel");

        // the slave sends the deepest listings first, all taken before the move
        remerge("/RemergeMoveDir/Incoming/Rel", slave, new LightRemoteInode("a.rar", LONG_AGO, 100L));
        remerge("/RemergeMoveDir/Incoming", slave,
                new LightRemoteInode("Rel", "drftpd", "drftpd", true, LONG_AGO, 0L));
        remerge("/RemergeMoveDir/Archive", slave);

        assertEquals(Set.of("mvA"), slavesOf("/RemergeMoveDir/Archive/Rel/a.rar"));
        assertFalse(new DirectoryHandle("/RemergeMoveDir/Incoming/Rel").exists(),
                "the old path came back from the stale listing");
    }

    /** A directory merged into an existing one by a rename: its old name does not come back either. */
    @Test
    public void testDirectoryMergedDuringRemergeIsNotCreatedAgain() throws Exception {
        RemoteSlave slave = new RemoteSlave("mgA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeMergeDir");
        VirtualFileSystemDirectory release = createDir(dir, "Rel");
        VirtualFileSystemDirectory target = createDir(dir, "Target");
        makeOld(createFile(release, "a.rar", 100L, "mgA"));
        makeOld(release);
        makeOld(target);
        makeOld(dir);
        slave.setRemerging(true);
        new DirectoryHandle("/RemergeMergeDir/Rel").renameToUnchecked(new DirectoryHandle("/RemergeMergeDir/Target"));
        assertFalse(new DirectoryHandle("/RemergeMergeDir/Rel").exists());

        remerge("/RemergeMergeDir/Rel", slave, new LightRemoteInode("a.rar", LONG_AGO, 100L));
        remerge("/RemergeMergeDir", slave, new LightRemoteInode("Rel", "drftpd", "drftpd", true, LONG_AGO, 0L));
        remerge("/RemergeMergeDir/Target", slave);

        assertEquals(Set.of("mgA"), slavesOf("/RemergeMergeDir/Target/a.rar"));
        assertFalse(new DirectoryHandle("/RemergeMergeDir/Rel").exists());
    }

    /**
     * Characterization: a rename done before the remerge started protects nothing (the listings are newer), and
     * listed names the VFS does not have are created, as before.
     */
    @Test
    public void testRenameBeforeRemergeChangesNothing() throws Exception {
        RemoteSlave slave = new RemoteSlave("rbA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeRenameBefore");
        VirtualFileSystemDirectory from = createDir(dir, "From");
        VirtualFileSystemDirectory to = createDir(dir, "To");
        VirtualFileSystemFile file = createFile(from, "x.rar", 100L, "rbA", "rbB");
        makeOld(file);
        makeOld(from);
        makeOld(to);
        makeOld(dir);
        file.rename("/RemergeRenameBefore/To/x.rar");
        clockPast(System.currentTimeMillis());
        slave.setRemerging(true);

        remerge("/RemergeRenameBefore/To", slave);
        remerge("/RemergeRenameBefore/From", slave, new LightRemoteInode("new.rar", LONG_AGO, 10L),
                new LightRemoteInode("x.rar", LONG_AGO, 100L));

        assertEquals(Set.of("rbB"), slavesOf("/RemergeRenameBefore/To/x.rar"));
        assertEquals(Set.of("rbA"), slavesOf("/RemergeRenameBefore/From/x.rar"));
        assertEquals(Set.of("rbA"), slavesOf("/RemergeRenameBefore/From/new.rar"));
    }

    /** Characterization: a name taken again after the rename is a normal listed file, not skipped. */
    @Test
    public void testNameReusedAfterRenameIsMergedAsBefore() throws Exception {
        RemoteSlave slave = new RemoteSlave("reuseA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeReuse");
        VirtualFileSystemFile file = createFile(dir, "x.rar", 100L, "reuseB");
        makeOld(file);
        makeOld(dir);
        slave.setRemerging(true);
        file.rename("/RemergeReuse/y.rar");
        makeOld(createFile(dir, "x.rar", 100L, "reuseB"));

        remerge("/RemergeReuse", slave, new LightRemoteInode("x.rar", LONG_AGO, 100L));

        assertEquals(Set.of("reuseA", "reuseB"), slavesOf("/RemergeReuse/x.rar"));
        assertEquals(0L, dir.getMovedAwayAt("X.RAR"));
    }

    /**
     * A copy from another slave (job manager, archive) adds the slave to the file without an upload: a listing taken
     * before the copy must not remove it, also when the archive then removed the source slave (the file would be
     * left without a slave and deleted from the VFS), and a listing taken during the copy is not a collision.
     */
    @Test
    public void testFileCopiedToTheSlaveDuringRemergeKeepsItsSlave() throws Exception {
        RemoteSlave slave = new RemoteSlave("cpA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeCopy");
        VirtualFileSystemFile mirrored = createFile(dir, "mirrored.rar", 100L, "cpB");
        VirtualFileSystemFile moved = createFile(dir, "moved.rar", 100L, "cpB");
        VirtualFileSystemFile partial = createFile(dir, "partial.rar", 100L, "cpB");
        makeOld(mirrored);
        makeOld(moved);
        makeOld(partial);
        makeOld(dir);
        slave.setRemerging(true);
        // what Job.logSuccess does after the copy, then Job.cleanup for an archive move
        mirrored.addSlaveAfterCopy("cpA");
        moved.addSlaveAfterCopy("cpA");
        moved.removeSlave("cpB");
        partial.addSlaveAfterCopy("cpA");

        List<String> collisions = remergeCollisions("/RemergeCopy", slave,
                new LightRemoteInode("partial.rar", LONG_AGO, 40L));

        assertEquals(Set.of("cpA", "cpB"), slavesOf("/RemergeCopy/mirrored.rar"));
        assertEquals(Set.of("cpA"), slavesOf("/RemergeCopy/moved.rar"));
        assertEquals(Set.of("cpA", "cpB"), slavesOf("/RemergeCopy/partial.rar"));
        assertEquals(100L, new FileHandle("/RemergeCopy/partial.rar").getSize());
        assertEquals(List.of(), collisions);
    }

    /** Characterization: a slave added before the remerge started, or another slave added, protects nothing. */
    @Test
    public void testSlaveAddedBeforeRemergeOrOtherSlaveAddedDoesNotKeepIt() throws Exception {
        RemoteSlave slave = new RemoteSlave("cpOldA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeCopyOld");
        VirtualFileSystemFile before = createFile(dir, "before.rar", 100L, "cpOldB");
        VirtualFileSystemFile other = createFile(dir, "other.rar", 100L, "cpOldA");
        makeOld(before);
        makeOld(other);
        makeOld(dir);
        before.addSlave("cpOldA");
        clockPast(System.currentTimeMillis());
        slave.setRemerging(true);
        other.addSlave("cpOldC");

        remerge("/RemergeCopyOld", slave);

        assertEquals(Set.of("cpOldB"), slavesOf("/RemergeCopyOld/before.rar"));
        assertEquals(Set.of("cpOldC"), slavesOf("/RemergeCopyOld/other.rar"));
    }

    /**
     * The remerge's own additions of the slave are not recorded as received: they keep nothing in memory and protect
     * nothing in a later remerge.
     */
    @Test
    public void testRemergeAddingTheSlaveRecordsNothing() throws Exception {
        RemoteSlave slave = new RemoteSlave("rmAddA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeOwnAdd");
        VirtualFileSystemFile file = createFile(dir, "x.rar", 100L, "rmAddB");
        makeOld(file);
        makeOld(dir);
        slave.setRemerging(true);

        remerge("/RemergeOwnAdd", slave, new LightRemoteInode("x.rar", LONG_AGO, 100L));

        assertEquals(Set.of("rmAddA", "rmAddB"), slavesOf("/RemergeOwnAdd/x.rar"));
        assertEquals(0L, file.getReceivedAt("rmAddA"));

        // a later remerge whose listing does not have it any more
        RemergeWindows.close("rmAddA");
        clockPast(System.currentTimeMillis());
        slave.setRemerging(true);
        remerge("/RemergeOwnAdd", slave);

        assertEquals(Set.of("rmAddB"), slavesOf("/RemergeOwnAdd/x.rar"));
    }

    private static LightRemoteInode listedDir(String name) {
        return new LightRemoteInode(name, "drftpd", "drftpd", true, LONG_AGO, 0L);
    }

    /**
     * A release wiped after its listing was processed: the listing of its parent still names it. That used to take
     * the slave offline.
     */
    @Test
    public void testDirectoryDeletedBeforeTheListingOfItsParent() throws Exception {
        RemoteSlave slave = new RemoteSlave("wipeA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeWipe");
        for (String name : List.of("First", "Last")) {
            makeOld(createFile(createDir(dir, name), "a.rar", 100L, "wipeA"));
        }
        makeOld(createFile(dir, "Middle.nfo", 10L, "wipeA"));
        slave.setRemerging(true);
        remerge("/RemergeWipe/First", slave, new LightRemoteInode("a.rar", LONG_AGO, 100L));
        remerge("/RemergeWipe/Last", slave, new LightRemoteInode("a.rar", LONG_AGO, 100L));
        // First sorts before what is left in the VFS, Last after it
        new DirectoryHandle("/RemergeWipe/First").deleteUnchecked();
        new DirectoryHandle("/RemergeWipe/Last").deleteUnchecked();

        remerge("/RemergeWipe", slave, listedDir("First"), listedDir("Last"),
                new LightRemoteInode("Middle.nfo", LONG_AGO, 10L));

        assertEquals(Set.of("Middle.nfo"), dir.getInodeNames());
        assertEquals(Set.of("wipeA"), slavesOf("/RemergeWipe/Middle.nfo"));
    }

    /** A release or file deleted before its listing is processed must not come back from that listing. */
    @Test
    public void testDeletedDuringRemergeIsNotCreatedAgain() throws Exception {
        RemoteSlave slave = new RemoteSlave("delA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeDelete");
        VirtualFileSystemDirectory release = createDir(dir, "Release");
        makeOld(createFile(createDir(release, "Sample"), "s.mkv", 10L, "delA"));
        makeOld(createFile(release, "a.rar", 100L, "delA"));
        makeOld(createFile(dir, "file.nfo", 10L, "delA"));
        makeOld(createFile(dir, "keep.nfo", 10L, "delA"));
        slave.setRemerging(true);
        new DirectoryHandle("/RemergeDelete/Release").deleteUnchecked();
        new FileHandle("/RemergeDelete/file.nfo").deleteUnchecked();

        remerge("/RemergeDelete/Release/Sample", slave, new LightRemoteInode("s.mkv", LONG_AGO, 10L));
        remerge("/RemergeDelete/Release", slave, new LightRemoteInode("a.rar", LONG_AGO, 100L), listedDir("Sample"));
        remerge("/RemergeDelete", slave, new LightRemoteInode("file.nfo", LONG_AGO, 10L),
                new LightRemoteInode("keep.nfo", LONG_AGO, 10L), listedDir("Release"));

        assertEquals(Set.of("keep.nfo"), dir.getInodeNames());

        // a file that is still on the slave is indexed again by the next remerge
        RemergeWindows.close("delA");
        clockPast(System.currentTimeMillis());
        slave.setRemerging(true);
        remerge("/RemergeDelete", slave, new LightRemoteInode("file.nfo", LONG_AGO, 10L),
                new LightRemoteInode("keep.nfo", LONG_AGO, 10L));
        assertTrue(exists("/RemergeDelete/file.nfo"));
    }

    /** A release uploaded again after it was deleted is kept, whatever the older listings have. */
    @Test
    public void testDirectoryUploadedAgainAfterItsDeletionIsKept() throws Exception {
        RemoteSlave slave = new RemoteSlave("againA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeAgain");
        makeOld(createFile(createDir(dir, "Release"), "a.rar", 100L, "againA"));
        slave.setRemerging(true);
        new DirectoryHandle("/RemergeAgain/Release").deleteUnchecked();
        createFile(createDir(dir, "Release"), "b.rar", 50L, "againA");

        remerge("/RemergeAgain", slave, listedDir("Release"));

        assertEquals(Set.of("againA"), slavesOf("/RemergeAgain/Release/b.rar"));
    }

    /**
     * Two slaves remerge, the first no longer has a file. Its remerge removes the file with its last known slave;
     * the second one, which has it too, must still bring it back.
     */
    @Test
    public void testFileLostByOneSlaveIsStillAddedForAnother() throws Exception {
        RemoteSlave first = new RemoteSlave("lostA");
        RemoteSlave second = new RemoteSlave("lostB");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeLost");
        makeOld(createFile(dir, "x.rar", 100L, "lostA"));
        makeOld(createFile(dir, "other.rar", 100L, "lostA"));
        first.setRemerging(true);
        second.setRemerging(true);

        remerge("/RemergeLost", first, new LightRemoteInode("other.rar", LONG_AGO, 100L));
        assertFalse(exists("/RemergeLost/x.rar"));
        remerge("/RemergeLost", second, new LightRemoteInode("x.rar", LONG_AGO, 100L));

        assertEquals(Set.of("lostB"), slavesOf("/RemergeLost/x.rar"));
    }

    /** Outside a remerge, renames, uploads and copies keep nothing in memory. */
    @Test
    public void testNothingRecordedWithoutARemerge() throws Exception {
        OnlineSlave slave = new OnlineSlave("noWinA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeNoWindow");
        VirtualFileSystemFile file = createFile(dir, "x.rar", 100L, "noWinB");
        RemoteTransfer upload = transfer(slave, false);
        file.addUpload(upload);
        file.removeUpload(upload);
        file.addSlaveAfterCopy("noWinC");
        file.rename("/RemergeNoWindow/y.rar");

        assertFalse(dir.hasMovedAwayRecords());
        assertEquals(0L, dir.getMovedAwayAt("x.rar"));
        assertEquals(0L, file.getReceivedAt("noWinA"));
        assertEquals(0L, file.getReceivedAt("noWinC"));
        assertTrue(file.getMovedAt() > 0L);
    }

    /** The moved-away records are dropped once no open remerge is older than them. */
    @Test
    public void testMovedAwayRecordsDroppedWhenNoRemergeNeedsThem() throws Exception {
        RemoteSlave first = new RemoteSlave("winA");
        RemoteSlave second = new RemoteSlave("winB");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeWindowsDrop");
        VirtualFileSystemFile early = createFile(dir, "early.rar", 100L, "winA");
        VirtualFileSystemFile late = createFile(dir, "late.rar", 100L, "winA");
        first.setRemerging(true);
        early.rename("/RemergeWindowsDrop/early2.rar");
        clockPast(System.currentTimeMillis());
        second.setRemerging(true);
        late.rename("/RemergeWindowsDrop/late2.rar");
        assertTrue(dir.getMovedAwayAt("early.rar") > 0L);
        assertTrue(dir.getMovedAwayAt("late.rar") > 0L);

        // the first remerge is over: only the second, newer one is left
        RemergeWindows.close("winA");
        assertEquals(0L, dir.getMovedAwayAt("early.rar"));
        assertTrue(dir.getMovedAwayAt("late.rar") > 0L);

        RemergeWindows.close("winB");
        assertFalse(dir.hasMovedAwayRecords());
    }

    /** A name skipped because it was moved away is not lost: the next remerge of the slave indexes it again. */
    @Test
    public void testNameSkippedAfterRenameComesBackAtNextRemerge() throws Exception {
        RemoteSlave slave = new RemoteSlave("backA");
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "RemergeComesBack");
        VirtualFileSystemFile file = createFile(dir, "a.rar", 100L, "backA");
        makeOld(file);
        makeOld(dir);
        slave.setRemerging(true);
        file.rename("/RemergeComesBack/b.rar");

        remerge("/RemergeComesBack", slave, new LightRemoteInode("a.rar", LONG_AGO, 100L));
        assertFalse(exists("/RemergeComesBack/a.rar"));
        assertEquals(Set.of("backA"), slavesOf("/RemergeComesBack/b.rar"));

        // the remerge queue is drained; say the slave's rename had failed and it still has both names
        RemergeWindows.close("backA");
        clockPast(System.currentTimeMillis());
        slave.setRemerging(true);
        remerge("/RemergeComesBack", slave, new LightRemoteInode("a.rar", LONG_AGO, 100L),
                new LightRemoteInode("b.rar", LONG_AGO, 100L));

        assertEquals(Set.of("backA"), slavesOf("/RemergeComesBack/a.rar"));
        assertEquals(Set.of("backA"), slavesOf("/RemergeComesBack/b.rar"));
    }

    private static RemoteTransfer transfer(RemoteSlave slave, boolean finished) throws Exception {
        TransferIndex index = new TransferIndex(1);
        return new RemoteTransfer(new ConnectInfo(1, index, new TransferStatus(0L, 0L, 0L, finished, index)), slave);
    }

    /** Two slaves remerge at the same time: the other one deletes files after this one read the directory. */
    @Test
    public void testFileDeletedByAnotherRemergeMeanwhile() throws Exception {
        VirtualFileSystemDirectory dir = createDir(vfs.getRoot(), "twoslaves");
        VirtualFileSystemDirectory sub = createDir(dir, "b-dir");
        for (VirtualFileSystemInode inode : List.of(createFile(dir, "a-gone", 10, "slave1"),
                createFile(sub, "file", 10, "slave1"), createFile(dir, "c-left", 10, "slave1", "slave2"))) {
            makeOld(inode);
        }
        RemoteSlave slave = GlobalContext.getGlobalContext().getSlaveManager().getRemoteSlave("slave1");
        slave.setRemerging(true);
        DirectoryHandle handle = new DirectoryHandle("/twoslaves") {
            @Override
            public Set<InodeHandle> getInodeHandlesUnchecked() throws FileNotFoundException {
                Set<InodeHandle> before = super.getInodeHandlesUnchecked();
                new FileHandle("/twoslaves/a-gone").deleteUnchecked();
                new DirectoryHandle("/twoslaves/b-dir").deleteUnchecked();
                return before;
            }
        };

        handle.remerge(new ArrayList<>(), slave, LONG_AGO);

        assertFalse(exists("/twoslaves/a-gone"));
        assertEquals(Set.of("slave2"), slavesOf("/twoslaves/c-left"));
    }
}
