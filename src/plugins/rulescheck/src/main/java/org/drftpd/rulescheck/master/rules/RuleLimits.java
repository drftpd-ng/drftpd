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
 * Limits on the rule files and on the regular expressions in them (limits.* in rulescheck.conf).
 *
 * @param fileKb      largest rule file, in KiB
 * @param rules       most rules in one file
 * @param regexLength longest regular expression or glob
 * @param regexMillis longest time one regular expression may run
 */
public record RuleLimits(int fileKb, int rules, int regexLength, int regexMillis) {

    public static final RuleLimits DEFAULT = new RuleLimits(256, 200, 300, 50);
}
