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
package org.drftpd.slave.protocol;

import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.slave.LightRemoteInode;
import org.drftpd.slave.Slave;
import org.drftpd.slave.network.AsyncResponseRemerge;
import org.drftpd.slave.network.AsyncResponseSiteBotMessage;
import org.drftpd.slave.vfs.Root;
import org.drftpd.slave.vfs.RootCollection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Characterizes what the slave sends to the master for a remerge: one listing per directory, with paths in the
 * master's form ("/a/b"), each directory after all of its subdirectories (DirectoryHandle.remerge() refuses a
 * subdirectory it does not know yet), the names of a listing in case-insensitive order (DirectoryHandle.remerge()
 * walks it side by side with the VFS directory sorted that way), the files of all roots merged, and the remerge
 * finishing even when an entry cannot be read.
 */
public class BasicHandlerRemergeTest {

    @TempDir
    Path tmp;

    static class StubSlave extends Slave {
        // never run: instances are made without calling a constructor (see newStubSlave)
        StubSlave() throws Exception {
            super(null);
        }

        List<AsyncResponse> sent;
        RootCollection roots;
        boolean offline;
        // run once, right after the first listing was sent: the remerge goes on only when it returns
        Runnable afterFirstListing;

        @Override
        public RootCollection getRoots() {
            return roots;
        }

        @Override
        public boolean isOnline() {
            return !offline;
        }

        @Override
        public boolean ignorePartialRemerge() {
            return false;
        }

        @Override
        public void sendResponse(AsyncResponse response) {
            synchronized (sent) {
                sent.add(response);
            }
            if (response instanceof AsyncResponseRemerge && afterFirstListing != null) {
                Runnable hook = afterFirstListing;
                afterFirstListing = null;
                hook.run();
            }
        }
    }

    // the handler's constructor already asks for the slave, before its own fields are set
    private static StubSlave _slave;

    static class TestHandler extends BasicHandler {
        TestHandler() {
            super(null);
        }

        @Override
        public Slave getSlaveObject() {
            return _slave;
        }
    }

    private static StubSlave newStubSlave() throws Exception {
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        StubSlave slave = (StubSlave) unsafe.getClass().getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StubSlave.class);
        slave.sent = new ArrayList<>();
        return slave;
    }

    @BeforeEach
    public void setUp() throws Exception {
        _slave = newStubSlave();
    }

    private void roots(String... names) throws Exception {
        List<Root> list = new ArrayList<>();
        for (String n : names) {
            list.add(new Root(Files.createDirectories(tmp.resolve(n)).toString()));
        }
        _slave.roots = new RootCollection(_slave, list);
    }

    private Path write(String rel, String content) throws IOException {
        Path p = tmp.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        return p;
    }

    private Path mkdir(String rel) throws IOException {
        return Files.createDirectories(tmp.resolve(rel));
    }

    /** Runs a remerge, returns what the handler returned; the listings sent are in {@link #listings()}. */
    private AsyncResponse remerge(boolean partial, long cutoff) throws Exception {
        return remerge("/", partial, cutoff);
    }

    private AsyncResponse remerge(String path, boolean partial, long cutoff) throws Exception {
        long now = System.currentTimeMillis();
        AsyncCommandArgument ac = new AsyncCommandArgument("0a", "remerge",
                new String[]{path, Boolean.toString(partial), Long.toString(cutoff), Long.toString(now), "false"});
        AsyncResponse returned = new TestHandler().handleRemerge(ac);
        // the remerge has sent everything when the handler returns; this also waits for anything late
        int last = -1;
        for (int i = 0; i < 100; i++) {
            int size;
            synchronized (_slave.sent) {
                size = _slave.sent.size();
            }
            if (size == last) {
                break;
            }
            last = size;
            Thread.sleep(100);
        }
        return returned;
    }

    private List<AsyncResponseRemerge> listings() {
        List<AsyncResponseRemerge> out = new ArrayList<>();
        synchronized (_slave.sent) {
            for (AsyncResponse r : _slave.sent) {
                if (r instanceof AsyncResponseRemerge arr) {
                    out.add(arr);
                }
            }
        }
        return out;
    }

    private Map<String, AsyncResponseRemerge> byPath() {
        Map<String, AsyncResponseRemerge> m = new LinkedHashMap<>();
        for (AsyncResponseRemerge arr : listings()) {
            assertNull(m.put(arr.getPath(), arr), "directory sent twice: " + arr.getPath());
        }
        return m;
    }

    private List<String> sitebotMessages() {
        List<String> out = new ArrayList<>();
        synchronized (_slave.sent) {
            for (AsyncResponse r : _slave.sent) {
                if (r instanceof AsyncResponseSiteBotMessage m) {
                    out.add(m.getMessage());
                }
            }
        }
        return out;
    }

    private static List<String> names(AsyncResponseRemerge arr) {
        return arr.getFiles().stream().map(LightRemoteInode::getName).toList();
    }

    private static LightRemoteInode inode(AsyncResponseRemerge arr, String name) {
        return arr.getFiles().stream().filter(i -> i.getName().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError(name + " not listed in " + arr.getPath()));
    }

    private static void assertCompleted(AsyncResponse returned) {
        assertNotNull(returned);
        assertEquals(AsyncResponse.class, returned.getClass(), "remerge did not complete normally: " + returned);
        assertEquals("0a", returned.getIndex());
    }

    @Test
    public void smallTreeIsSentWithMasterPaths() throws Exception {
        roots("r1");
        write("r1/rel/a.rar", "12345");
        write("r1/rel/b.sfv", "1");
        write("r1/rel/Sample/s.mkv", "123");
        mkdir("r1/empty");

        assertCompleted(remerge(false, 0L));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertEquals(Set.of("/", "/rel", "/rel/Sample", "/empty"), m.keySet());
        assertEquals(Set.of("empty", "rel"), new HashSet<>(names(m.get("/"))));
        assertEquals(Set.of("a.rar", "b.sfv", "Sample"), new HashSet<>(names(m.get("/rel"))));
        assertEquals(List.of("s.mkv"), names(m.get("/rel/Sample")));
        assertTrue(m.get("/empty").getFiles().isEmpty());
    }

    @Test
    public void sizesTypesAndTimesComeFromDisk() throws Exception {
        roots("r1");
        Path f = write("r1/rel/a.rar", "12345");
        Files.setLastModifiedTime(f, FileTime.fromMillis(1_600_000_000_000L));
        mkdir("r1/rel/Sample");

        assertCompleted(remerge(false, 0L));
        AsyncResponseRemerge rel = byPath().get("/rel");
        assertNotNull(rel);
        LightRemoteInode a = inode(rel, "a.rar");
        assertTrue(a.isFile());
        assertEquals(5L, a.length());
        assertEquals(1_600_000_000_000L, a.lastModified());
        assertTrue(inode(rel, "Sample").isDirectory());
        assertEquals(Files.getLastModifiedTime(tmp.resolve("r1/rel")).toMillis(), rel.getLastModified());
    }

    @Test
    public void namesAreInCaseInsensitiveOrderNotDirectoriesFirst() throws Exception {
        roots("r1");
        write("r1/rel/a.rar", "1");
        write("r1/rel/B.r00", "1");
        write("r1/rel/z.nfo", "1");
        mkdir("r1/rel/Sample");
        mkdir("r1/rel/Proof");

        assertCompleted(remerge(false, 0L));
        assertEquals(List.of("a.rar", "B.r00", "Proof", "Sample", "z.nfo"), names(byPath().get("/rel")));
    }

    @Test
    public void everyDirectoryIsSentAfterItsSubdirectories() throws Exception {
        roots("r1");
        write("r1/a/b/c/f", "1");
        write("r1/a/x/f", "1");
        write("r1/z/f", "1");

        assertCompleted(remerge(false, 0L));
        List<String> order = listings().stream().map(AsyncResponseRemerge::getPath).toList();
        for (String p : order) {
            if (p.equals("/")) {
                continue;
            }
            String parent = p.substring(0, p.lastIndexOf('/'));
            if (parent.isEmpty()) {
                parent = "/";
            }
            assertTrue(order.indexOf(p) < order.indexOf(parent), p + " sent after its parent: " + order);
        }
    }

    @Test
    public void twoRootsWithTheSameDirectoryAreMerged() throws Exception {
        roots("r1", "r2");
        write("r1/rel/x.rar", "1");
        write("r2/rel/y.rar", "22");
        write("r2/other/z", "1");

        assertCompleted(remerge(false, 0L));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertEquals(Set.of("/", "/rel", "/other"), m.keySet());
        assertEquals(List.of("x.rar", "y.rar"), names(m.get("/rel")));
        assertEquals(List.of("other", "rel"), names(m.get("/")));
    }

    @Test
    public void sameFileInTwoRootsDoesNotStopTheRemerge() throws Exception {
        roots("r1", "r2");
        write("r1/rel/dup.rar", "1");
        write("r2/rel/dup.rar", "1");
        write("r2/rel/other.rar", "1");

        assertCompleted(remerge(false, 0L));
        AsyncResponseRemerge rel = byPath().get("/rel");
        assertNotNull(rel);
        assertEquals(List.of("dup.rar", "other.rar"), names(rel));
    }

    @Test
    public void symbolicLinksAreNotListed() throws Exception {
        roots("r1");
        Path target = write("r1/rel/real.rar", "1");
        mkdir("r1/target");
        try {
            Files.createSymbolicLink(tmp.resolve("r1/rel/link.rar"), target);
            Files.createSymbolicLink(tmp.resolve("r1/rel/linkdir"), tmp.resolve("r1/target"));
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "cannot create symbolic links here: " + e);
        }

        assertCompleted(remerge(false, 0L));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertEquals(List.of("real.rar"), names(m.get("/rel")));
        assertFalse(m.containsKey("/rel/linkdir"));
        assertEquals(2, sitebotMessages().stream().filter(s -> s.contains("symbolic link")).count(),
                sitebotMessages().toString());
    }

    @Test
    public void remergeOfADirectoryListsOnlyThatDirectory() throws Exception {
        // SITE REMERGE <slave> run in a directory
        roots("r1", "r2");
        write("r1/rel/a.rar", "1");
        write("r2/rel/Sample/s.mkv", "1");
        write("r1/other/b.rar", "1");

        assertCompleted(remerge("/rel", false, 0L));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertEquals(Set.of("/rel", "/rel/Sample"), m.keySet());
        assertEquals(List.of("a.rar", "Sample"), names(m.get("/rel")));
    }

    @Test
    public void remergeOfADirectoryTheSlaveDoesNotHaveSendsItEmpty() throws Exception {
        roots("r1");
        write("r1/other/b.rar", "1");

        assertCompleted(remerge("/missing", false, 0L));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertEquals(Set.of("/missing"), m.keySet());
        assertTrue(m.get("/missing").getFiles().isEmpty());
    }

    @Test
    public void unreadableDirectoryIsListedEmpty() throws Exception {
        roots("r1");
        write("r1/locked/secret", "1");
        write("r1/open/file", "1");
        Runnable restore = denyListing(tmp.resolve("r1/locked"));
        try {
            assertCompleted(remerge(false, 0L));
            Map<String, AsyncResponseRemerge> m = byPath();
            assertEquals(List.of("locked", "open"), names(m.get("/")));
            assertTrue(m.get("/locked").getFiles().isEmpty());
        } finally {
            restore.run();
        }
    }

    @Test
    public void sameFileInTwoRootsUsesTheCopyOfTheFirstRoot() throws Exception {
        roots("r1", "r2");
        write("r1/rel/dup.rar", "1");
        write("r2/rel/dup.rar", "22");

        assertCompleted(remerge(false, 0L));
        assertEquals(1L, inode(byPath().get("/rel"), "dup.rar").length());
        assertTrue(sitebotMessages().stream().anyMatch(t -> t.contains("multiple roots") && t.contains("dup.rar")),
                sitebotMessages().toString());
    }

    @Test
    public void directoryInTwoRootsHasTheNewestTime() throws Exception {
        roots("r1", "r2");
        write("r1/rel/x.rar", "1");
        write("r2/rel/y.rar", "1");
        Files.setLastModifiedTime(tmp.resolve("r1/rel"), FileTime.fromMillis(1_600_000_000_000L));
        Files.setLastModifiedTime(tmp.resolve("r2/rel"), FileTime.fromMillis(1_700_000_000_000L));

        assertCompleted(remerge(false, 0L));
        assertEquals(1_700_000_000_000L, byPath().get("/rel").getLastModified());
    }

    @Test
    public void partialRemergeSendsTheParentOfANewDirectory() throws Exception {
        roots("r1");
        long old = System.currentTimeMillis() - 3_600_000L;
        long cutoff = System.currentTimeMillis() - 600_000L;
        Path f = write("r1/rel/new/a.rar", "1");
        Files.setLastModifiedTime(f, FileTime.fromMillis(old));
        // the new directory is newer than the cutoff, its parent is not
        Files.setLastModifiedTime(tmp.resolve("r1/rel"), FileTime.fromMillis(old));
        Files.setLastModifiedTime(tmp.resolve("r1"), FileTime.fromMillis(old));

        assertCompleted(remerge(true, cutoff));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertTrue(m.containsKey("/rel/new"), m.keySet().toString());
        assertTrue(m.containsKey("/rel"), "the listing of /rel names the new directory: " + m.keySet());
        assertFalse(m.containsKey("/"), m.keySet().toString());
    }

    @Test
    public void unreadableDirectoryDoesNotStopTheRemerge() throws Exception {
        roots("r1");
        write("r1/locked/secret", "1");
        write("r1/open/file", "1");
        Path locked = tmp.resolve("r1/locked");
        Runnable restore = denyListing(locked);
        try {
            AsyncResponse returned = remerge(false, 0L);
            assertCompleted(returned);
            Map<String, AsyncResponseRemerge> m = byPath();
            assertEquals(List.of("file"), names(m.get("/open")));
            assertTrue(m.containsKey("/"));
            assertTrue(sitebotMessages().stream().anyMatch(t -> t.contains("locked")), sitebotMessages().toString());
        } finally {
            restore.run();
        }
    }

    @Test
    public void partialRemergeSendsADirectoryWhoseFileWasRewritten() throws Exception {
        roots("r1");
        long old = System.currentTimeMillis() - 3_600_000L;
        long cutoff = System.currentTimeMillis() - 600_000L;
        Path f = write("r1/rel/a.rar", "rewritten in place");
        Files.setLastModifiedTime(tmp.resolve("r1/rel"), FileTime.fromMillis(old));
        Files.setLastModifiedTime(tmp.resolve("r1"), FileTime.fromMillis(old));
        // the file is newer than the cutoff, its directory is not
        Files.setLastModifiedTime(f, FileTime.fromMillis(System.currentTimeMillis()));

        assertCompleted(remerge(true, cutoff));
        AsyncResponseRemerge rel = byPath().get("/rel");
        assertNotNull(rel, "partial remerge skipped /rel whose a.rar changed after the cutoff");
        assertEquals(18L, inode(rel, "a.rar").length());
    }

    @Test
    public void partialRemergeSendsADirectoryAFileWasDeletedFrom() throws Exception {
        roots("r1");
        long old = System.currentTimeMillis() - 3_600_000L;
        long cutoff = System.currentTimeMillis() - 600_000L;
        Files.setLastModifiedTime(write("r1/rel/a.rar", "1"), FileTime.fromMillis(old));
        Path deleted = write("r1/rel/b.rar", "2");
        Files.setLastModifiedTime(tmp.resolve("r1/rel"), FileTime.fromMillis(old));
        Files.setLastModifiedTime(tmp.resolve("r1"), FileTime.fromMillis(old));
        // only the time of the directory tells it; on Windows the listing of its parent still has the old time
        Files.delete(deleted);

        assertCompleted(remerge(true, cutoff));
        AsyncResponseRemerge rel = byPath().get("/rel");
        assertNotNull(rel, "partial remerge skipped /rel after b.rar was deleted from it");
        assertEquals(List.of("a.rar"), names(rel));
    }

    /**
     * Two roots, so that this also runs where one directory cannot hold both names. Where the file system ignores case
     * (Windows, macOS) "sub" is the second root's part of "Sub" and both are merged.
     */
    @Test
    public void onlyOneOfTwoNamesThatDifferByCaseIsSent() throws Exception {
        roots("r1", "r2");
        write("r1/rel/A.txt", "1");
        write("r2/rel/a.txt", "22");
        write("r1/rel/Sub/one", "1");
        write("r2/rel/sub/two", "2");
        write("r2/rel/sub/deep/three", "3");

        assertCompleted(remerge(false, 0L));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertEquals(List.of("A.txt", "Sub"), names(m.get("/rel")));
        assertEquals(1L, inode(m.get("/rel"), "A.txt").length());
        boolean ignoresCase = Files.exists(tmp.resolve("r1/REL"));
        assertEquals(ignoresCase ? List.of("deep", "one", "two") : List.of("one"), names(m.get("/rel/Sub")));
        assertEquals(ignoresCase, m.containsKey("/rel/Sub/deep"), m.keySet().toString());
        assertTrue(m.keySet().stream().noneMatch(k -> k.startsWith("/rel/sub")), m.keySet().toString());
        assertEquals(ignoresCase ? 1 : 2, sitebotMessages().stream().filter(t -> t.contains("differ only by case")).count(),
                sitebotMessages().toString());
    }

    @Test
    public void aDirectoryWithTheNameOfAFileOfAnEarlierRootIsLeftOut() throws Exception {
        roots("r1", "r2");
        write("r1/rel/x", "1");
        write("r2/rel/x/inside", "2");

        assertCompleted(remerge(false, 0L));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertTrue(inode(m.get("/rel"), "x").isFile());
        assertFalse(m.containsKey("/rel/x"), m.keySet().toString());
    }

    @Test
    public void partialRemergeSkipsUnchangedDirectories() throws Exception {
        roots("r1");
        long old = System.currentTimeMillis() - 3_600_000L;
        long cutoff = System.currentTimeMillis() - 600_000L;
        Path f = write("r1/rel/a.rar", "1");
        Files.setLastModifiedTime(f, FileTime.fromMillis(old));
        Files.setLastModifiedTime(tmp.resolve("r1/rel"), FileTime.fromMillis(old));
        Files.setLastModifiedTime(tmp.resolve("r1"), FileTime.fromMillis(old));

        assertCompleted(remerge(true, cutoff));
        assertFalse(byPath().containsKey("/rel"));
    }

    /** Without waiting for the end of the walk, with several roots too: /b is only read after /a was sent. */
    @Test
    public void directoriesAreSentDuringTheWalk() throws Exception {
        roots("r1", "r2");
        write("r1/a/one", "1");
        write("r2/a/two", "1");
        write("r1/b/one", "1");
        write("r2/b/two", "1");
        _slave.afterFirstListing = () -> writeUnchecked("r2/b/late");

        assertCompleted(remerge(false, 0L));
        assertEquals(List.of("/a", "/b", "/"), listings().stream().map(AsyncResponseRemerge::getPath).toList());
        assertEquals(List.of("one", "two"), names(byPath().get("/a")));
        assertEquals(List.of("late", "one", "two"), names(byPath().get("/b")));
    }

    /** The master refuses a listing that names a subdirectory it does not know. */
    @Test
    public void aDirectoryDeletedDuringTheWalkIsNotNamedByItsParent() throws Exception {
        roots("r1", "r2");
        write("r1/a/f", "1");
        mkdir("r1/b");
        mkdir("r1/c");
        mkdir("r2/c");
        _slave.afterFirstListing = () -> {
            try {
                Files.delete(tmp.resolve("r1/b"));
                // still in the other root
                Files.delete(tmp.resolve("r1/c"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };

        assertCompleted(remerge(false, 0L));
        Map<String, AsyncResponseRemerge> m = byPath();
        assertEquals(Set.of("/a", "/c", "/"), m.keySet());
        assertEquals(List.of("a", "c"), names(m.get("/")));
        assertTrue(sitebotMessages().stream().noneMatch(t -> t.contains("check permissions")),
                sitebotMessages().toString());
    }

    @Test
    public void nothingMoreIsSentOnceTheSlaveIsOffline() throws Exception {
        roots("r1");
        write("r1/a/f", "1");
        write("r1/b/f", "1");
        _slave.afterFirstListing = () -> _slave.offline = true;

        assertNull(remerge(false, 0L));
        assertEquals(Set.of("/a"), byPath().keySet());
    }

    @Test
    public void aPauseHoldsUpTheWalk() throws Exception {
        roots("r1");
        write("r1/a/f", "1");
        write("r1/b/f", "1");
        write("r1/c/f", "1");
        AsyncCommandArgument ac = new AsyncCommandArgument("0b", "remergePause", "");
        List<String> whilePaused = new ArrayList<>();
        Thread resume = new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                // resume at once
            }
            listings().forEach(l -> whilePaused.add(l.getPath()));
            // the walk stops before it sends /b, so /c is only read after the resume
            writeUnchecked("r1/c/late");
            new TestHandler().handleRemergeResume(ac);
        });
        _slave.afterFirstListing = () -> {
            new TestHandler().handleRemergePause(ac);
            resume.start();
        };

        try {
            assertCompleted(remerge(false, 0L));
            resume.join();
        } finally {
            new TestHandler().handleRemergeResume(ac);
        }
        assertEquals(List.of("/a"), whilePaused);
        assertEquals(List.of("f", "late"), names(byPath().get("/c")));
    }

    private void writeUnchecked(String rel) {
        try {
            write(rel, "1");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Takes away the right to list a directory, returns how to give it back; skips the test where it cannot. */
    private static Runnable denyListing(Path dir) throws IOException {
        AclFileAttributeView acl = Files.getFileAttributeView(dir, AclFileAttributeView.class);
        if (acl != null) {
            List<AclEntry> before = acl.getAcl();
            List<AclEntry> denied = new ArrayList<>();
            denied.add(AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(acl.getOwner())
                    .setPermissions(AclEntryPermission.LIST_DIRECTORY, AclEntryPermission.READ_DATA).build());
            denied.addAll(before);
            acl.setAcl(denied);
            return () -> {
                try {
                    acl.setAcl(before);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            };
        }
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"));
        } catch (UnsupportedOperationException e) {
            assumeTrue(false, "cannot change permissions here");
        }
        assumeTrue(!Files.isReadable(dir), "running as a user that reads everything (root?)");
        return () -> {
            try {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };
    }
}
