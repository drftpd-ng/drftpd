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
package org.drftpd.zipscript.master.relstats;

import org.drftpd.common.util.Bytes;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.util.Time;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.zipscript.master.RaceNameMasker;
import org.drftpd.zipscript.master.RescanAccess;

import java.io.FileNotFoundException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * SITE RELSTATS [dir]: who raced a release, how fast and on which slaves.
 */
public class ReleaseStatsCommands extends CommandInterface {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public CommandResponse doSITE_RELSTATS(CommandRequest request) {
        User user = request.getSession().getUserNull(request.getUser());
        String path = request.hasArgument() ? request.getArgument().trim() : ".";
        try {
            // a directory hidden from the user (privpath) is treated as if it did not exist
            InodeHandle target = request.hasArgument()
                    ? RescanAccess.resolve(request.getCurrentDirectory(), path, user)
                    : request.getCurrentDirectory();
            if (target == null || !target.isDirectory()) {
                return new CommandResponse(550, path + " is not a directory");
            }
            DirectoryHandle dir = (DirectoryHandle) target;
            ReleaseStats stats = ReleaseStatsHook.load(dir);
            CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
            if (stats != null) {
                // files may have been deleted, wiped or renamed since the last upload; nothing is saved here
                ReleaseStatsHook.refresh(dir, stats);
            }
            ReleaseStats.Summary summary = stats == null ? null : stats.summary();
            if (summary == null) {
                response.addComment("No release statistics for " + dir.getPath() + (ReleaseStatsHook.isEnabled()
                        ? "" : " (relstats.enabled is off in zipscript.conf)"));
                return response;
            }
            report(dir.getName(), stats, summary, RaceNameMasker.load(), RaceNameMasker.sectionOf(dir),
                    ZoneId.systemDefault()).forEach(response::addComment);
            return response;
        } catch (FileNotFoundException e) {
            return new CommandResponse(550, path + " is not a directory");
        }
    }

    static List<String> report(String release, ReleaseStats stats, ReleaseStats.Summary s, RaceNameMasker masker,
                               String section, ZoneId zone) {
        List<String> lines = new ArrayList<>();
        lines.add("Release stats of " + release);
        lines.add(s.files() + " files, " + Bytes.formatBytes(s.bytes()) + ", average " + speed(s.speed())
                + ", peak " + speed(s.peak()));
        lines.add("First upload " + date(s.first(), zone) + ", last " + date(s.last(), zone) + ", race "
                + Time.formatTime(s.last() - s.first()));
        lines.add("Users:");
        int position = 1;
        for (ReleaseStats.Position user : s.users()) {
            String group = stats.groupOf(user.name());
            lines.add(line(position++, masker.user(user.name(), group, section) + "/"
                    + text(masker.groupOf(user.name(), group, section)), user));
        }
        lines.add("Groups:");
        position = 1;
        for (ReleaseStats.Position group : s.groups()) {
            lines.add(line(position++, text(groupName(stats, group.name(), masker, section)), group));
        }
        lines.add("Slaves: " + String.join(", ", s.slaves()));
        if (stats.getDropped() > 0) {
            lines.add("Not counted: " + (stats.getDropped() < ReleaseStats.MAX_UPLOADS ? "" : "at least ")
                    + stats.getDropped() + " uploads over the limit of " + ReleaseStats.MAX_UPLOADS);
        }
        return lines;
    }

    /* a group whose members are all hidden would tell which group they are in */
    private static String groupName(ReleaseStats stats, String group, RaceNameMasker masker, String section) {
        Set<String> users = stats.usersOf(group);
        String first = users.iterator().next();
        boolean allHidden = users.stream().allMatch(u -> !u.equals(masker.user(u, group, section)));
        return allHidden ? masker.groupOf(first, group, section) : masker.group(group, section);
    }

    private static String text(String group) {
        return group == null || group.isEmpty() ? "-" : group;
    }

    private static String line(int position, String name, ReleaseStats.Position p) {
        return position + ". " + name + " " + p.files() + " files " + Bytes.formatBytes(p.bytes()) + " "
                + speed(p.speed());
    }

    private static String speed(long bytesPerSecond) {
        return Bytes.formatBytes(bytesPerSecond) + "/s";
    }

    private static String date(long millis, ZoneId zone) {
        return TIME.format(Instant.ofEpochMilli(millis).atZone(zone));
    }
}
