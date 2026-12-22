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
package org.drftpd.zipscript.master.files;

import org.drftpd.common.util.Bytes;
import org.drftpd.zipscript.master.Percent;

import java.util.List;
import java.util.Locale;

/**
 * The text of the race stats file (racestats.file.enabled in zipscript.conf). Plain ASCII, so it reads the same
 * in every FTP client and text viewer.
 */
final class RaceStatsText {

    private static final String LINE = "%3s  %-32s %7s %10s %12s %6s\r\n";

    private RaceStatsText() {
    }

    /**
     * One line of the users or the groups.
     *
     * @param name  as shown, already masked if hidden (hideuser.*)
     * @param speed in bytes per second
     */
    record Position(String name, int files, long bytes, long speed) {
    }

    /**
     * @param release name of the release
     * @param users   sorted, best first
     * @param groups  sorted, best first
     * @param total   the whole release, its name is not used
     */
    static String format(String release, List<Position> users, List<Position> groups, Position total) {
        StringBuilder sb = new StringBuilder("Race stats of ").append(release).append("\r\n");
        table(sb, "Users", users, total.files());
        table(sb, "Groups", groups, total.files());
        sb.append("\r\n").append(line("", "Total", total, total.files()));
        return sb.toString();
    }

    private static void table(StringBuilder sb, String title, List<Position> positions, int totalFiles) {
        sb.append("\r\n").append(String.format(Locale.ROOT, LINE, "#", title, "Files", "Size", "Speed", "Share"));
        int number = 1;
        for (Position position : positions) {
            sb.append(line(String.valueOf(number++), position.name(), position, totalFiles));
        }
    }

    private static String line(String number, String name, Position p, int totalFiles) {
        return String.format(Locale.ROOT, LINE, number, name, p.files(), Bytes.formatBytes(p.bytes()),
                Bytes.formatBytes(p.speed()) + "/s", Percent.of(p.files(), totalFiles) + "%");
    }
}
