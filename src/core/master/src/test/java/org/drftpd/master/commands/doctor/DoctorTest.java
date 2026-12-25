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
package org.drftpd.master.commands.doctor;

import org.drftpd.common.slave.DiskStatus;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.slavemanagement.SlaveStatus;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The network, slave and index checks, and the reply of the command.
 */
public class DoctorTest {

    private static class FakeSlave extends RemoteSlave {
        private final boolean _online;
        private final boolean _available;
        private final long _free;
        private final long _total;
        private final String _address;

        FakeSlave(boolean online, boolean available, long free, long total, String address) {
            super("slave1");
            _online = online;
            _available = available;
            _free = free;
            _total = total;
            _address = address;
        }

        @Override
        public void commit() {
        }

        @Override
        public boolean isOnline() {
            return _online;
        }

        @Override
        public boolean isAvailable() {
            return _available;
        }

        @Override
        public String getRemoteAddress() {
            return _address;
        }

        @Override
        public SlaveStatus getSlaveStatus() {
            return new SlaveStatus(new DiskStatus(_free, _total), 0, 0, 0, 0, 0, 0);
        }
    }

    private static List<CheckResult.Level> levels(List<CheckResult> results) {
        return results.stream().map(CheckResult::level).toList();
    }

    private static Properties config(String... keysAndValues) {
        Properties cfg = new Properties();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            cfg.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return cfg;
    }

    private static final CheckResult.Level OK = CheckResult.Level.OK;
    private static final CheckResult.Level WARN = CheckResult.Level.WARN;
    private static final CheckResult.Level FAIL = CheckResult.Level.FAIL;

    @Test
    public void bindAddresses() {
        assertEquals(List.of(OK), levels(NetworkCheck.run(config(), List.of(), null)));
        assertEquals(List.of(OK, OK), levels(NetworkCheck.run(
                config("master.ip", "127.0.0.1", "master.slave.ip", "*", "master.data.ip", " "), List.of(), null)));
        // 192.0.2.0/24 is reserved for documentation: valid, but never an address of this host
        assertEquals(List.of(FAIL), levels(NetworkCheck.run(config("master.ip", "192.0.2.1"), List.of(), null)));
        List<CheckResult> results = NetworkCheck.run(config("master.data.ip", "127.0.0.1,"), List.of("master.data.ip"), null);
        assertEquals(List.of(OK, FAIL, WARN), levels(results));
        assertTrue(results.get(1).message().contains("master.data.ip"), results.toString());
    }

    @Test
    public void pasvAddr() {
        assertEquals(List.of(OK, OK), levels(NetworkCheck.run(config(), List.of(), "203.0.113.10")));
        assertEquals(List.of(OK, FAIL), levels(NetworkCheck.run(config(), List.of(), "not a host")));
    }

    @Test
    public void slaves() {
        assertEquals(List.of(WARN), levels(SlaveCheck.run(List.of())));
        assertEquals(List.of(OK), levels(SlaveCheck.run(List.of(new FakeSlave(true, true, 5, 10, "203.0.113.10")))));
        assertEquals(List.of(FAIL), levels(SlaveCheck.run(List.of(new FakeSlave(false, false, 0, 0, "N/A")))));
        assertEquals(List.of(WARN), levels(SlaveCheck.run(List.of(new FakeSlave(true, false, 5, 10, "203.0.113.10")))));
        assertEquals(List.of(WARN), levels(SlaveCheck.run(List.of(new FakeSlave(true, true, 0, 10, "203.0.113.10")))));
        assertEquals(List.of(FAIL), levels(SlaveCheck.run(List.of(new FakeSlave(true, true, 0, 0, "203.0.113.10")))));
    }

    @Test
    public void addressesOfTheSlaves() {
        // clients on the internet can't reach the address this slave connected from
        FakeSlave vpn = new FakeSlave(true, true, 5, 10, "10.8.0.5");
        assertEquals(List.of(OK, WARN), levels(SlaveCheck.run(List.of(vpn))));
        vpn.setProperty("pasv_addr", "203.0.113.10");
        assertEquals(List.of(OK), levels(SlaveCheck.run(List.of(vpn))));
        vpn.setProperty("pasv_addr", "not a host");
        assertEquals(List.of(OK, FAIL), levels(SlaveCheck.run(List.of(vpn))));
        // the slave sent a public bind.data.ip: clients are given that one
        FakeSlave data = new FakeSlave(true, true, 5, 10, "10.8.0.5") {
            @Override
            public String getDefaultPassiveAddress() {
                return "198.51.100.20";
            }
        };
        assertEquals(List.of(OK), levels(SlaveCheck.run(List.of(data))));
        // went offline between two reads
        assertEquals(List.of(OK), levels(SlaveCheck.run(List.of(new FakeSlave(true, true, 5, 10, "N/A")))));
    }

    @Test
    public void index(@TempDir Path userdata) throws IOException {
        Path index = userdata.resolve("index");
        assertEquals(List.of(OK), levels(IndexCheck.run(Map.of("inodes", "12"), index)));
        assertEquals(List.of(WARN), levels(IndexCheck.run(Map.of("inodes", "12", "rebuild", "in progress"), index)));
        Files.createDirectory(userdata.resolve("index.incompatible-20261222"));
        List<CheckResult> results = IndexCheck.run(Map.of("inodes", "12"), index);
        assertEquals(List.of(OK, WARN), levels(results));
        assertTrue(results.get(1).message().contains("index.incompatible-20261222"), results.toString());
    }

    @Test
    public void replyHasOneLinePerResultAndASummary() {
        CommandResponse response = Doctor.report(List.of(CheckResult.ok("a", "fine"),
                CheckResult.warn("b", "line\r\n230 fake"), CheckResult.fail("c", "bad"), CheckResult.ok("d", "fine")));
        assertEquals(200, response.getCode());
        assertEquals(List.of("OK   a: fine", "WARN b: line 230 fake", "FAIL c: bad", "OK   d: fine",
                "2 OK, 1 WARN, 1 FAIL"), response.getComment());
    }

    @Test
    public void aCheckThatBreaksIsAFail() {
        List<CheckResult> results = Doctor.guarded("x", () -> {
            throw new IllegalStateException("boom");
        });
        assertEquals(List.of(FAIL), levels(results));
        assertTrue(results.get(0).message().contains("boom"));
    }

    @Test
    public void unknownArgumentShowsTheHelp() {
        assertThrows(ImproperUsageException.class, () -> new Doctor().doSITE_DOCTOR(
                new CommandRequest("everything", "SITE DOCTOR", new DirectoryHandle("/"), "siteop")));
    }
}
