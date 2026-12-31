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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.doctor.CheckResult;
import org.drftpd.master.commands.doctor.Doctor;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfoStatus;

import java.util.ArrayList;
import java.util.List;

/**
 * Adds the state of MediaInfo on each slave to SITE DOCTOR. The slaves are asked when the command runs, so an
 * installation that was just done shows.
 */
public class MediaInfoDoctor {

    private static final Logger logger = LogManager.getLogger(MediaInfoDoctor.class);

    private static final String NAME = "mediainfo";

    /** For all slaves together. A slave stops a MediaInfo that hangs earlier than this. */
    private static final int TIMEOUT_MILLIS = 15_000;

    /** Longest text of a slave that is shown. */
    private static final int MAX_LENGTH = 200;

    /** A question that was sent to a slave. */
    private record Question(RemoteSlave slave, String index, long generation) {
    }

    @CommandHook(commands = "doSITE_DOCTOR", type = HookType.POST)
    public void doctorHook(CommandRequest request, CommandResponse response) {
        String scope = request.hasArgument() ? request.getArgument().trim() : "all";
        if (response.getCode() == 200 && (scope.equalsIgnoreCase("all") || scope.equalsIgnoreCase("slaves"))) {
            MediaInfoIssuer issuer = (MediaInfoIssuer) GlobalContext.getGlobalContext().getSlaveManager()
                    .getProtocolCentral().getIssuerForClass(MediaInfoIssuer.class);
            Doctor.addResults(response, check(GlobalContext.getGlobalContext().getSlaveManager().getSlaves(), issuer,
                    TIMEOUT_MILLIS));
        }
    }

    static List<CheckResult> check(List<RemoteSlave> slaves, MediaInfoIssuer issuer, int timeoutMillis) {
        // all slaves are asked before the first answer is waited for, so that slow ones do not add up
        List<Question> questions = new ArrayList<>();
        for (RemoteSlave slave : slaves) {
            if (slave.isOnline()) { // the slaves check tells about the others
                long generation = slave.getConnectionGeneration();
                try {
                    questions.add(new Question(slave, issuer.issueStatusToSlave(slave), generation));
                } catch (SlaveUnavailableException e) {
                    logger.debug("Slave {} went offline", slave.getName(), e);
                }
            }
        }
        long end = System.nanoTime() + timeoutMillis * 1_000_000L;
        List<CheckResult> results = new ArrayList<>();
        for (Question q : questions) {
            int left = (int) Math.max(1, (end - System.nanoTime()) / 1_000_000L);
            try {
                results.add(result(q.slave().getName(), q.slave().fetchOptionalResponse(q.index(), left, q.generation())));
            } catch (RemoteIOException e) {
                logger.debug("Slave {} did not tell the state of MediaInfo", q.slave().getName(), e);
                results.add(CheckResult.warn(NAME, q.slave().getName() + " did not tell whether MediaInfo works, see its log"));
            } catch (SlaveUnavailableException e) {
                logger.debug("Slave {} went offline", q.slave().getName(), e);
            }
        }
        return results;
    }

    /** @param response the answer, null when the slave is too old to know the question */
    static CheckResult result(String slave, AsyncResponse response) {
        if (!(response instanceof AsyncResponseMediaInfoStatus status)) {
            return CheckResult.ok(NAME, slave + ": unknown, the slave runs an older version that does not tell");
        }
        if (status.getProblem() == null) {
            String version = clean(status.getVersion());
            return CheckResult.ok(NAME, slave + " has MediaInfo " + (version.isEmpty() ? "(unknown version)" : version));
        }
        return CheckResult.warn(NAME, slave + " has no MediaInfo that works, there is no media info for its files. Run "
                + "install-deps.sh (install-deps.bat on Windows) there. Reason: " + clean(status.getProblem()));
    }

    /** The text comes from the slave and goes to FTP and IRC clients: plain ASCII only, and not too long. */
    private static String clean(String text) {
        if (text == null) {
            return "";
        }
        String clean = text.replaceAll("[^ -~]", "?").trim();
        return clean.length() > MAX_LENGTH ? clean.substring(0, MAX_LENGTH) + "..." : clean;
    }
}
