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

/**
 * The result of one check of SITE DOCTOR, shown as one line: level, name of the check, message.
 *
 * @param level   how bad it is
 * @param check   short name of the check, e.g. "tls"
 * @param message one line of text. Control characters are replaced by spaces, because a message can quote a value
 *                from a file or an exception, and a line break would start a new FTP reply or IRC line
 */
public record CheckResult(Level level, String check, String message) {

    public enum Level {
        OK, WARN, FAIL
    }

    public CheckResult {
        message = message.replaceAll("\\p{Cntrl}+", " ");
    }

    public static CheckResult ok(String check, String message) {
        return new CheckResult(Level.OK, check, message);
    }

    public static CheckResult warn(String check, String message) {
        return new CheckResult(Level.WARN, check, message);
    }

    public static CheckResult fail(String check, String message) {
        return new CheckResult(Level.FAIL, check, message);
    }

    /** @return the line shown to the user, e.g. "WARN tls: ..." */
    public String toLine() {
        return String.format("%-4s %s: %s", level, check, message);
    }
}
