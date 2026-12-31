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
 * The mediainfo plugin is optional. Code that uses its classes runs only when they are there.
 */
public final class MediaInfoPlugin {

    private static final boolean PRESENT = hasClasses("common.MediaInfo", "common.MediaInfoValues",
            "master.AudioLanguageRule", "master.MediaInfoEvent");

    private MediaInfoPlugin() {
    }

    public static boolean isPresent() {
        return PRESENT;
    }

    private static boolean hasClasses(String... names) {
        try {
            for (String name : names) {
                Class.forName("org.drftpd.mediainfo." + name, false, MediaInfoPlugin.class.getClassLoader());
            }
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
