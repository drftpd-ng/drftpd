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
package org.drftpd.traffic.master;

import org.drftpd.common.util.Bytes;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * SITE SLOWKICKS [user]: what the traffic plugin did to slow and stalled transfers.
 */
public class TrafficCommands extends CommandInterface {

    static final int SHOWN = 20;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public CommandResponse doSITE_SLOWKICKS(CommandRequest request) {
        KickHistory history = TrafficManager.getTrafficManager().getHistory();
        String user = request.hasArgument() ? request.getArgument().trim() : null;
        return report(history, user);
    }

    static CommandResponse report(KickHistory history, String user) {
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        if (!history.isEnabled()) {
            response.addComment("No kick history is kept, see history.size in traffic.conf");
            return response;
        }
        List<KickHistory.Entry> entries = history.latest(user, SHOWN);
        if (entries.isEmpty()) {
            response.addComment(user == null ? "No entry" : "No entry for " + user);
        }
        for (KickHistory.Entry entry : entries) {
            response.addComment(line(entry, ZoneId.systemDefault()));
        }
        return response;
    }

    static String line(KickHistory.Entry e, ZoneId zone) {
        String file = e.release().endsWith("/") ? e.release() + e.file() : e.release() + "/" + e.file();
        return TIME.format(Instant.ofEpochMilli(e.time()).atZone(zone)) + " " + e.action() + " " + e.user() + " "
                + Bytes.formatBytes(e.speed()) + "/s"
                + (e.minSpeed() > 0 ? " (min " + Bytes.formatBytes(e.minSpeed()) + "/s)" : "") + " " + file;
    }
}
