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
import org.drftpd.slave.Slave;
import org.drftpd.slave.network.AsyncResponseRemerge;
import org.drftpd.slave.vfs.Root;
import org.drftpd.slave.vfs.RootCollection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A remerge answers the master only when every directory was listed and sent, also when the threads of an earlier
 * remerge are still there (they are kept for 5 minutes and count as idle until they pick up the first directory).
 */
public class BasicHandlerRemergeEndTest {

    /** A slave with the given roots that records the responses sent outside the handler's return value. */
    static class StubSlave extends Slave {
        // never run: instances are made without calling a constructor (see newStubSlave)
        StubSlave() throws Exception {
            super(null);
        }

        List<AsyncResponse> sent;
        RootCollection roots;
        int threads;

        @Override
        public boolean isOnline() {
            return true;
        }

        @Override
        public boolean threadedRemerge() {
            return true;
        }

        @Override
        public int threadedThreads() {
            return threads;
        }

        @Override
        public int rootCollectionThreads() {
            return 1;
        }

        @Override
        public RootCollection getRoots() {
            return roots;
        }

        @Override
        public synchronized void sendResponse(AsyncResponse response) {
            sent.add(response);
        }

        synchronized List<String> takeSentPaths() {
            List<String> paths = new ArrayList<>();
            for (AsyncResponse ar : sent) {
                if (ar instanceof AsyncResponseRemerge) {
                    paths.add(((AsyncResponseRemerge) ar).getPath());
                }
            }
            sent.clear();
            return paths;
        }
    }

    /** Fails on one directory, as an unexpected error while it is listed would. */
    static class FailingRoots extends RootCollection {
        private final String _failing;
        private final boolean _error;

        FailingRoots(Slave slave, List<Root> roots, String failing, boolean error) throws IOException {
            super(slave, roots);
            _failing = failing;
            _error = error;
        }

        @Override
        public TreeSet<String> getLocalInodes(String path, boolean concurrent) {
            if (path.equals(_failing)) {
                if (_error) {
                    throw new OutOfMemoryError("test failure on " + path);
                }
                throw new IllegalStateException("test failure on " + path);
            }
            return super.getLocalInodes(path, concurrent);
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

    @TempDir
    Path _root;

    private static StubSlave newStubSlave(int threads) throws Exception {
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        StubSlave slave = (StubSlave) unsafe.getClass().getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StubSlave.class);
        slave.sent = new ArrayList<>();
        slave.threads = threads;
        return slave;
    }

    @BeforeEach
    public void setUp() throws Exception {
        for (String dir : new String[]{"REQUESTS/REQUEST-a", "REQUESTS/REQUEST-b", "TV/Rel-1/Sample", "TV/Rel-2"}) {
            Files.createDirectories(_root.resolve(dir));
            Files.write(_root.resolve(dir).resolve("file.bin"), new byte[]{1, 2, 3});
        }
    }

    private TestHandler newHandler(int threads) throws Exception {
        _slave = newStubSlave(threads);
        _slave.roots = new RootCollection(_slave, List.of(new Root(_root.toString())));
        return new TestHandler();
    }

    /** path, partial, skip age cutoff, master time, instant online: as BasicIssuer sends them */
    private static void remerge(TestHandler handler) {
        AsyncResponse r = handler.handleRemerge(new AsyncCommandArgument("0a", "remerge",
                new String[]{"/", "false", "0", "0", "false"}));
        assertEquals(AsyncResponse.class, r.getClass(), "the remerge must end without an error");
        assertEquals("0a", r.getIndex());
    }

    private static void assertAllSentParentsLast(List<String> sent, String... expected) {
        assertEquals(new TreeSet<>(List.of(expected)), new TreeSet<>(sent));
        assertEquals(expected.length, sent.size(), "each directory is sent once: " + sent);
        for (String parent : sent) {
            for (String child : sent) {
                if (!child.equals(parent) && child.startsWith(parent.equals("/") ? "/" : parent + "/")) {
                    assertTrue(sent.indexOf(child) < sent.indexOf(parent), child + " must come before " + parent + ": " + sent);
                }
            }
        }
    }

    private static final String[] ALL = {"/", "/REQUESTS", "/REQUESTS/REQUEST-a", "/REQUESTS/REQUEST-b", "/TV",
            "/TV/Rel-1", "/TV/Rel-1/Sample", "/TV/Rel-2"};

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void secondRemergeSendsEverythingBeforeItAnswers() throws Exception {
        for (int threads : new int[]{1, 4}) {
            TestHandler handler = newHandler(threads);
            for (int i = 0; i < 10; i++) {
                remerge(handler);
                assertAllSentParentsLast(_slave.takeSentPaths(), ALL);
            }
        }
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void remergeAfterADirectoryWasRenamedEnds() throws Exception {
        TestHandler handler = newHandler(1);
        remerge(handler);
        remerge(handler);
        // what SITE REQFILLED does between two SITE REMERGE
        Files.move(_root.resolve("REQUESTS/REQUEST-a"), _root.resolve("REQUESTS/FILLED-a"));
        _slave.takeSentPaths();
        remerge(handler);
        assertAllSentParentsLast(_slave.takeSentPaths(), "/", "/REQUESTS", "/REQUESTS/FILLED-a",
                "/REQUESTS/REQUEST-b", "/TV", "/TV/Rel-1", "/TV/Rel-1/Sample", "/TV/Rel-2");
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void aDirectoryThatFailsDoesNotBlockItsParents() throws Exception {
        for (boolean error : new boolean[]{false, true}) {
            TestHandler handler = newHandler(1);
            _slave.roots = new FailingRoots(_slave, List.of(new Root(_root.toString())), "/TV/Rel-1", error);
            remerge(handler);
            assertAllSentParentsLast(_slave.takeSentPaths(), "/", "/REQUESTS", "/REQUESTS/REQUEST-a",
                    "/REQUESTS/REQUEST-b", "/TV", "/TV/Rel-2");
        }
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void remergeEndsWhenThePoolCannotStartAThread() throws Exception {
        TestHandler handler = newHandler(4);
        Field f = BasicHandler.class.getDeclaredField("_pool");
        f.setAccessible(true);
        ThreadPoolExecutor pool = (ThreadPoolExecutor) f.get(handler);
        ThreadFactory normal = pool.getThreadFactory();
        AtomicInteger started = new AtomicInteger();
        pool.setThreadFactory(r -> {
            if (started.incrementAndGet() > 1) {
                throw new OutOfMemoryError("test: unable to create native thread");
            }
            return normal.newThread(r);
        });
        // the first thread lists "/" and can't hand over its subdirectories
        remerge(handler);
        assertFalse(_slave.takeSentPaths().contains("/"), "a directory that was not fully listed is not sent");
        pool.setThreadFactory(normal);
        remerge(handler);
        assertAllSentParentsLast(_slave.takeSentPaths(), ALL);
    }
}
