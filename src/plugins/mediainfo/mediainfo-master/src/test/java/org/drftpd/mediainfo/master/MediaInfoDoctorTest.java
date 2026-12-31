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
package org.drftpd.mediainfo.master;

import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.doctor.CheckResult;
import org.drftpd.master.commands.doctor.Doctor;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfoStatus;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lines about MediaInfo in SITE DOCTOR. */
public class MediaInfoDoctorTest {

    private interface Answer {
        AsyncResponse get(String index) throws SlaveUnavailableException, RemoteIOException;
    }

    private static class FakeSlave extends RemoteSlave {
        private final Answer _answer;
        private final List<String> _log;

        FakeSlave(String name, List<String> log, Answer answer) {
            super(name);
            _log = log;
            _answer = answer;
        }

        @Override
        public boolean isOnline() {
            return _answer != null;
        }

        @Override
        public String fetchIndex() {
            return "07";
        }

        @Override
        public synchronized void sendCommand(AsyncCommandArgument command) {
            _log.add(getName() + " asked " + command.getName());
        }

        @Override
        public AsyncResponse fetchOptionalResponse(String index, int wait, long generation)
                throws SlaveUnavailableException, RemoteIOException {
            assertTrue(wait > 0, "0 would wait forever");
            _log.add(getName() + " answers");
            return _answer.get(index);
        }
    }

    private final List<String> _log = new ArrayList<>();

    private String line(Answer answer) {
        List<CheckResult> results = MediaInfoDoctor.check(List.of(new FakeSlave("s1", _log, answer)),
                new MediaInfoIssuer(), 1000);
        assertEquals(1, results.size());
        return results.getFirst().toLine();
    }

    @Test
    public void theStateOfASlave() {
        assertEquals("OK   mediainfo: s1 has MediaInfo 26.05",
                line(i -> new AsyncResponseMediaInfoStatus(i, "26.05", null)));
        assertEquals("OK   mediainfo: s1 has MediaInfo (unknown version)",
                line(i -> new AsyncResponseMediaInfoStatus(i, "", null)));
        String missing = line(i -> new AsyncResponseMediaInfoStatus(i, "", "mediainfo was not found"));
        assertTrue(missing.startsWith("WARN mediainfo: s1 has no MediaInfo that works"), missing);
        assertTrue(missing.contains("install-deps.sh"), missing);
        assertTrue(missing.endsWith("Reason: mediainfo was not found"), missing);
    }

    @Test
    public void anOlderSlaveIsUnknownAndNoWarning() {
        assertEquals("OK   mediainfo: s1: unknown, the slave runs an older version that does not tell", line(i -> null));
    }

    @Test
    public void aSlaveThatDoesNotAnswerIsAWarning() {
        assertTrue(line(i -> {
            throw new RemoteIOException(new IOException("too late"));
        }).startsWith("WARN mediainfo: s1 did not tell"));
    }

    @Test
    public void slavesThatAreOfflineAreLeftOut() {
        assertEquals(List.of(), MediaInfoDoctor.check(List.of(new FakeSlave("off", _log, null),
                new FakeSlave("gone", _log, i -> {
                    throw new SlaveUnavailableException("gone");
                })), new MediaInfoIssuer(), 1000));
        assertEquals(List.of("gone asked mediaInfoStatus", "gone answers"), _log);
    }

    @Test
    public void allSlavesAreAskedBeforeTheFirstAnswerIsWaitedFor() {
        Answer ok = i -> new AsyncResponseMediaInfoStatus(i, "26.05", null);
        MediaInfoDoctor.check(List.of(new FakeSlave("a", _log, ok), new FakeSlave("b", _log, ok)),
                new MediaInfoIssuer(), 0);
        assertEquals(List.of("a asked mediaInfoStatus", "b asked mediaInfoStatus", "a answers", "b answers"), _log);
    }

    @Test
    public void theTextOfASlaveIsCleanedAndCut() {
        String line = line(i -> new AsyncResponseMediaInfoStatus(i, "", "a\r\n230 b\u0002\u00e9" + "x".repeat(5000)));
        assertTrue(line.contains("Reason: a??230 b??xxx"), line);
        assertTrue(line.length() < 500, "length " + line.length());
    }

    @Test
    public void theSummaryStaysLastAndCountsTheLines() {
        CommandResponse response = new CommandResponse(200, "ok");
        Doctor.addResults(response, List.of(CheckResult.ok("disk", "fine")));
        response.addComment("OK   other: added by a plugin after the summary");
        Doctor.addResults(response, List.of(CheckResult.warn("mediainfo", "missing"), CheckResult.ok("mediainfo", "x")));
        assertEquals(List.of("OK   disk: fine", "OK   other: added by a plugin after the summary", "WARN mediainfo: missing", "OK   mediainfo: x",
                "3 OK, 1 WARN, 0 FAIL"), response.getComment());
    }
}
