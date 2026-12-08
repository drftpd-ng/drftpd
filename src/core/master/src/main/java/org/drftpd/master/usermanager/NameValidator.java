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
package org.drftpd.master.usermanager;

import java.util.regex.Pattern;

/**
 * Checks the names given to new users and groups (create and rename).
 * The name is used as a file name by the user manager and as a token in many commands, so only
 * 1 to 32 characters among A-Z a-z 0-9 . _ - are accepted, starting with a letter, a digit or _,
 * not ending with a dot and not a reserved Windows device name (con, prn, aux, nul, com0-9, lpt0-9).
 * Names already stored on disk are not checked, so existing accounts keep working.
 */
public final class NameValidator {

    public static final int MAX_LENGTH = 32;

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0," + (MAX_LENGTH - 1) + "}");

    private static final Pattern WINDOWS_RESERVED = Pattern.compile("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?");

    private NameValidator() {
    }

    public static boolean isValid(String name) {
        return name != null && NAME.matcher(name).matches() && !name.endsWith(".")
                && !WINDOWS_RESERVED.matcher(name).matches();
    }

    /**
     * @param kind "user" or "group", used in the error message
     * @throws IllegalArgumentException if the name can't be used for a new user or group
     */
    public static void check(String kind, String name) {
        if (!isValid(name)) {
            throw new IllegalArgumentException("Invalid " + kind + " name: use 1-" + MAX_LENGTH
                    + " characters among A-Z a-z 0-9 . _ - starting with a letter, a digit or _"
                    + " (no trailing dot, no reserved device name like con or nul)");
        }
    }

    public static void checkUserName(String name) {
        check("user", name);
    }

    public static void checkGroupName(String name) {
        check("group", name);
    }
}
