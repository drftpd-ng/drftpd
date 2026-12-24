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
package org.drftpd.rulescheck.master.rules;

/**
 * The check of one rule. Each family of checks runs in its own stage, on its own data.
 */
public sealed interface Check permits NameCheck, PackCheck, MediaCheck {

    enum Status {PASS, FAIL, UNKNOWN}

    /** @param detail what is wrong in this release, or why there is no result; empty for PASS */
    record Outcome(Status status, String detail) {
        static final Outcome PASS = new Outcome(Status.PASS, "");

        static Outcome fail(String detail) {
            return new Outcome(Status.FAIL, detail);
        }

        static Outcome unknown(String detail) {
            return new Outcome(Status.UNKNOWN, detail);
        }
    }
}
