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
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.slave.exceptions.FileExistsException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for #328: a slave reporting a file as missing while the master asks for its
 * checksum (e.g. during a nuke, delete, move or wipe) must not be set offline. Also: a checksum
 * timeout keeps the slave online, every slave is asked at most once, and concurrent requests for
 * the same file share one scan.
 */
public class FileHandleChecksumTest {

    private static VirtualFileSystem vfs;

    @BeforeAll
    static void setUp() {
        vfs = VirtualFileSystem.getVirtualFileSystem();
    }

    @AfterAll
    static void tearDown() throws Exception {
        for (String file : vfs.getRoot().getInodeNames()) {
            vfs.getRoot().getInodeByName(file).delete();
        }
        FileUtils.deleteDirectory(new File("userdata"));
    }

    /**
     * A slave whose checksum reply is scripted by the test and which records whether it was set offline.
     */
    static class StubSlave extends RemoteSlave {
        private final Exception _failure;
        private final long _checksum;
        volatile boolean wentOffline = false;
        final AtomicInteger calls = new AtomicInteger();
        int checksumCalls = 0;
        // when set, the checksum call waits for it (to keep a scan running)
        volatile CountDownLatch release;
        // counted down when the checksum call starts
        final CountDownLatch entered = new CountDownLatch(1);
        volatile int responseTimeout = 60000;

        StubSlave(String name, long checksum) {
            super(name);
            _failure = null;
            _checksum = checksum;
        }

        StubSlave(String name, Exception failure) {
            super(name);
            _failure = failure;
            _checksum = 0L;
        }

        @Override
        public long getCheckSumForPath(String path) throws IOException, SlaveUnavailableException {
            checksumCalls++;
            calls.incrementAndGet();
            entered.countDown();
            CountDownLatch latch = release;
            if (latch != null) {
                try {
                    latch.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (_failure instanceof IOException io) {
                throw io;
            }
            if (_failure instanceof SlaveUnavailableException sue) {
                throw sue;
            }
            return _checksum;
        }

        @Override
        public int getResponseTimeout() {
            return responseTimeout;
        }

        @Override
        public void setOffline(Throwable t, long generation) {
            wentOffline = true;
        }
    }

    /**
     * A FileHandle that uses the given slaves, in order, instead of asking the SlaveManager.
     */
    static class StubFileHandle extends FileHandle {
        private final List<StubSlave> _slaves;

        StubFileHandle(String path, StubSlave... slaves) {
            super(path);
            _slaves = Arrays.asList(slaves);
        }

        @Override
        public Collection<RemoteSlave> getAvailableSlaves() throws NoAvailableSlaveException {
            List<RemoteSlave> available = new ArrayList<>();
            for (StubSlave slave : _slaves) {
                if (!slave.wentOffline) {
                    available.add(slave);
                }
            }
            if (available.isEmpty()) {
                throw new NoAvailableSlaveException();
            }
            return available;
        }
    }

    private static String createFile(String name) throws FileExistsException {
        vfs.getRoot().createFile(name, "drftpd", "drftpd", "slave1", 1024L);
        return "/" + name;
    }

    @Test
    public void testMissingOnOneSlaveUsesNextSlave() throws Exception {
        String path = createFile("crcMissingOnFirst");
        StubSlave missing = new StubSlave("slave1", new FileNotFoundException(path + " wasn't found in any root"));
        StubSlave good = new StubSlave("slave2", 0xCAFEL);

        long checksum = new StubFileHandle(path, missing, good).getCheckSumFromSlave();

        assertEquals(0xCAFEL, checksum);
        assertFalse(missing.wentOffline, "A slave that is missing the file must not be set offline");
        assertFalse(good.wentOffline);
        assertEquals(1, missing.checksumCalls, "The slave missing the file should only be asked once");
    }

    @Test
    public void testMissingOnAllSlavesThrowsFileNotFound() throws Exception {
        String path = createFile("crcMissingEverywhere");
        StubSlave first = new StubSlave("slave1", new FileNotFoundException(path + " wasn't found in any root"));
        StubSlave second = new StubSlave("slave2", new FileNotFoundException(path + " wasn't found in any root"));

        assertThrows(FileNotFoundException.class,
                () -> new StubFileHandle(path, first, second).getCheckSumFromSlave());

        assertFalse(first.wentOffline, "A slave that is missing the file must not be set offline");
        assertFalse(second.wentOffline, "A slave that is missing the file must not be set offline");
    }

    @Test
    public void testOtherIOErrorStillSetsSlaveOffline() throws Exception {
        String path = createFile("crcIOError");
        StubSlave broken = new StubSlave("slave1", new IOException("Input/output error"));
        StubSlave good = new StubSlave("slave2", 0xBEEFL);

        long checksum = new StubFileHandle(path, broken, good).getCheckSumFromSlave();

        assertEquals(0xBEEFL, checksum);
        assertTrue(broken.wentOffline, "A real I/O error should still set the slave offline");
        assertFalse(good.wentOffline);
    }

    // --- characterization of the normal path (same result before and after the timeout/coalescing change) ---

    @Test
    public void testFirstSlaveAnswersAndChecksumIsCached() throws Exception {
        String path = createFile("crcNormal");
        StubSlave good = new StubSlave("slave1", 0x1234L);

        assertEquals(0x1234L, new StubFileHandle(path, good).getCheckSumFromSlave());

        assertEquals(1, good.checksumCalls);
        assertFalse(good.wentOffline);
        assertEquals(0x1234L, new FileHandle(path).getCheckSumCached(), "The checksum is stored in the VFS");
    }

    @Test
    public void testEmptyFileDoesNotAskAnySlave() throws Exception {
        vfs.getRoot().createFile("crcEmpty", "drftpd", "drftpd", "slave1", 0L);
        StubSlave good = new StubSlave("slave1", 0x1234L);

        assertEquals(0L, new StubFileHandle("/crcEmpty", good).getCheckSumFromSlave());
        assertEquals(0, good.checksumCalls);
    }

    @Test
    public void testNoAvailableSlave() throws Exception {
        String path = createFile("crcNoSlave");
        assertThrows(NoAvailableSlaveException.class, () -> new StubFileHandle(path).getCheckSumFromSlave());
    }

    @Test
    public void testFileMissingFromVfs() {
        assertThrows(FileNotFoundException.class,
                () -> new StubFileHandle("/crcNoSuchFile", new StubSlave("slave1", 1L)).getCheckSumFromSlave());
    }

    // --- timeouts and the walk over the slaves ---

    @Test
    public void testTimeoutKeepsSlaveOnlineAndUsesNextSlave() throws Exception {
        String path = createFile("crcTimeoutFirst");
        StubSlave slow = new StubSlave("slave1", new SlaveResponseTimeoutException("too slow"));
        StubSlave good = new StubSlave("slave2", 0xF00DL);

        assertEquals(0xF00DL, new StubFileHandle(path, slow, good).getCheckSumFromSlave());

        assertFalse(slow.wentOffline, "A checksum timeout must not set the slave offline");
        assertEquals(1, slow.checksumCalls);
    }

    @Test
    public void testTimeoutOnEverySlaveThrowsNoAvailableSlave() throws Exception {
        String path = createFile("crcTimeoutAll");
        StubSlave first = new StubSlave("slave1", new SlaveResponseTimeoutException("too slow"));
        StubSlave second = new StubSlave("slave2", new SlaveResponseTimeoutException("too slow"));

        assertThrows(NoAvailableSlaveException.class,
                () -> new StubFileHandle(path, first, second).getCheckSumFromSlave());

        assertFalse(first.wentOffline);
        assertFalse(second.wentOffline);
        assertEquals(1, first.checksumCalls, "Each slave is asked once");
        assertEquals(1, second.checksumCalls, "Each slave is asked once");
    }

    @Test
    public void testUnavailableSlaveThatStaysListedDoesNotLoopForever() throws Exception {
        String path = createFile("crcUnavailable");
        // throws SlaveUnavailableException but is still returned by getAvailableSlaves (e.g. it reconnected)
        StubSlave flapping = new StubSlave("slave1", new SlaveUnavailableException("reconnected"));

        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                assertThrows(NoAvailableSlaveException.class,
                        () -> new StubFileHandle(path, flapping).getCheckSumFromSlave()));
        assertEquals(1, flapping.checksumCalls);
    }

    // The file is reported missing only when every slave asked said so. Before, a slave that failed was set offline
    // and the walk then threw FileNotFoundException because the remaining slaves had all reported the file missing.

    @Test
    public void testMissingOnOneAndTimeoutOnOtherIsNoAvailableSlave() throws Exception {
        String path = createFile("crcMissingAndTimeout");
        StubSlave missing = new StubSlave("slave1", new FileNotFoundException("gone"));
        StubSlave slow = new StubSlave("slave2", new SlaveResponseTimeoutException("too slow"));

        // the slow slave may well have the file: a rescan must not report it gone
        assertThrows(NoAvailableSlaveException.class,
                () -> new StubFileHandle(path, missing, slow).getCheckSumFromSlave());
        assertFalse(missing.wentOffline);
        assertFalse(slow.wentOffline);
    }

    @Test
    public void testTimeoutOnOneAndMissingOnOtherIsNoAvailableSlave() throws Exception {
        String path = createFile("crcTimeoutAndMissing");
        StubSlave slow = new StubSlave("slave1", new SlaveResponseTimeoutException("too slow"));
        StubSlave missing = new StubSlave("slave2", new FileNotFoundException("gone"));

        assertThrows(NoAvailableSlaveException.class,
                () -> new StubFileHandle(path, slow, missing).getCheckSumFromSlave());
    }

    @Test
    public void testMissingOnOneAndIOErrorOnOtherIsNoAvailableSlave() throws Exception {
        String path = createFile("crcMissingAndIOError");
        StubSlave missing = new StubSlave("slave1", new FileNotFoundException("gone"));
        StubSlave broken = new StubSlave("slave2", new IOException("Input/output error"));

        assertThrows(NoAvailableSlaveException.class,
                () -> new StubFileHandle(path, missing, broken).getCheckSumFromSlave());
        assertTrue(broken.wentOffline, "Unchanged: a real I/O error sets the slave offline");
    }

    @Test
    public void testMissingOnOneAndUnavailableOtherIsNoAvailableSlave() throws Exception {
        String path = createFile("crcMissingAndUnavailable");
        StubSlave missing = new StubSlave("slave1", new FileNotFoundException("gone"));
        StubSlave offline = new StubSlave("slave2", new SlaveUnavailableException("went offline"));

        assertThrows(NoAvailableSlaveException.class,
                () -> new StubFileHandle(path, missing, offline).getCheckSumFromSlave());
    }

    // --- coalescing of concurrent scans ---

    private static void awaitFirstCall(StubSlave slave) throws InterruptedException {
        assertTrue(slave.entered.await(10, TimeUnit.SECONDS), "The first request never reached the slave");
    }

    /** Counts down once per request that joins a running scan, just before it starts waiting. */
    private static CountDownLatch countJoins(int expected) {
        CountDownLatch joined = new CountDownLatch(expected);
        FileHandle.joinHook = joined::countDown;
        return joined;
    }

    @AfterEach
    void clearJoinHook() {
        FileHandle.joinHook = null;
    }

    @Test
    public void testConcurrentRequestsShareOneScan() throws Exception {
        String path = createFile("crcCoalesce");
        StubSlave slave = new StubSlave("slave1", 0xABCDL);
        slave.release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Long>> results = new ArrayList<>();
            results.add(pool.submit(() -> new StubFileHandle(path, slave).getCheckSumFromSlave()));
            // the first request is inside the slave call: the others join it
            awaitFirstCall(slave);
            CountDownLatch joined = countJoins(3);
            for (int i = 0; i < 3; i++) {
                results.add(pool.submit(() -> new StubFileHandle(path, slave).getCheckSumFromSlave()));
            }
            assertTrue(joined.await(10, TimeUnit.SECONDS), "The other requests must join the running scan");
            slave.release.countDown();
            for (Future<Long> result : results) {
                assertEquals(0xABCDL, result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, slave.calls.get(), "Concurrent requests for the same file must share one scan");
        assertEquals(0, FileHandle.activeChecksumScans(), "Finished scans are removed");

        // a later request scans again
        slave.release = null;
        assertEquals(0xABCDL, new StubFileHandle(path, slave).getCheckSumFromSlave());
        assertEquals(2, slave.calls.get());
    }

    @Test
    public void testWaitersGetTheFailureOfTheSharedScan() throws Exception {
        String path = createFile("crcCoalesceFailure");
        StubSlave missing = new StubSlave("slave1", new FileNotFoundException("gone"));
        missing.release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Long> first = pool.submit(() -> new StubFileHandle(path, missing).getCheckSumFromSlave());
            awaitFirstCall(missing);
            CountDownLatch joined = countJoins(1);
            Future<Long> second = pool.submit(() -> new StubFileHandle(path, missing).getCheckSumFromSlave());
            assertTrue(joined.await(10, TimeUnit.SECONDS), "The second request must join the running scan");
            missing.release.countDown();
            for (Future<Long> result : List.of(first, second)) {
                ExecutionException e = assertThrows(ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS));
                assertInstanceOf(FileNotFoundException.class, e.getCause());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, missing.calls.get());
        assertEquals(0, FileHandle.activeChecksumScans());
    }

    @Test
    public void testJoinedRequestDoesNotWaitForeverForAStuckScan() throws Exception {
        String path = createFile("crcCoalesceStuck");
        StubSlave stuck = new StubSlave("slave1", 0x55L);
        stuck.responseTimeout = 100;
        stuck.release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            Future<Long> first = pool.submit(() -> new StubFileHandle(path, stuck).getCheckSumFromSlave());
            awaitFirstCall(stuck);
            // the scan hangs (e.g. no free index on that slave): a request that joins it gives up after the
            // bounded wait instead of hanging with it
            assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                    assertThrows(NoAvailableSlaveException.class,
                            () -> new StubFileHandle(path, stuck).getCheckSumFromSlave()));
            stuck.release.countDown();
            assertEquals(0x55L, first.get(10, TimeUnit.SECONDS));
        } finally {
            stuck.release.countDown();
            pool.shutdownNow();
        }
        assertEquals(1, stuck.calls.get(), "The request that gave up did not start a scan of its own");
        assertEquals(0, FileHandle.activeChecksumScans());
    }

    @Test
    public void testJoinWaitIsTwiceTheTimeoutPerSlave() throws Exception {
        String path = createFile("crcJoinWait");
        StubSlave first = new StubSlave("slave1", 1L);
        StubSlave second = new StubSlave("slave2", 1L);
        StubSlave third = new StubSlave("slave3", 1L);

        // the bound of the scan itself: each slave once, an index wait and a reply wait each
        assertEquals(3 * 2 * 60000L, new StubFileHandle(path, first, second, third).joinWaitMillis());
    }

    @Test
    public void testJoinWaitHasNoLimitWhenASlaveTimeoutIsZero() throws Exception {
        String path = createFile("crcJoinWaitZero");
        StubSlave unlimited = new StubSlave("slave1", 1L);
        unlimited.responseTimeout = 0;
        StubSlave other = new StubSlave("slave2", 1L);

        // a timeout of 0 means "wait forever" for the reply itself
        assertEquals(FileHandle.NO_JOIN_LIMIT, new StubFileHandle(path, other, unlimited).joinWaitMillis());
    }

    @Test
    public void testJoinedRequestWaitsForTheScanWhenTheTimeoutIsZero() throws Exception {
        String path = createFile("crcCoalesceNoTimeout");
        StubSlave slave = new StubSlave("slave1", 0x99L);
        slave.responseTimeout = 0;
        slave.release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Long> first = pool.submit(() -> new StubFileHandle(path, slave).getCheckSumFromSlave());
            awaitFirstCall(slave);
            CountDownLatch joined = countJoins(1);
            Future<Long> second = pool.submit(() -> new StubFileHandle(path, slave).getCheckSumFromSlave());
            assertTrue(joined.await(10, TimeUnit.SECONDS), "The second request must join the running scan");
            // still waiting, not failed at once
            Thread.sleep(200);
            assertFalse(second.isDone(), "A joined request must not give up at once when the timeout is 0");
            slave.release.countDown();
            assertEquals(0x99L, first.get(10, TimeUnit.SECONDS));
            assertEquals(0x99L, second.get(10, TimeUnit.SECONDS));
        } finally {
            slave.release.countDown();
            pool.shutdownNow();
        }
        assertEquals(1, slave.calls.get());
    }

    @Test
    public void testSocketTimeoutReportedByTheSlaveStillSetsItOffline() throws Exception {
        String path = createFile("crcSlaveSocketTimeout");
        // a timeout inside the slave (its own I/O) is a plain SocketTimeoutException, not the master giving up
        StubSlave broken = new StubSlave("slave1", new SocketTimeoutException("Read timed out"));
        StubSlave good = new StubSlave("slave2", 0x77L);

        assertEquals(0x77L, new StubFileHandle(path, broken, good).getCheckSumFromSlave());

        assertTrue(broken.wentOffline, "Unchanged: an I/O error reported by the slave sets it offline");
        assertFalse(good.wentOffline);
    }
}
