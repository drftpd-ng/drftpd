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
package org.drftpd.srr.master;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the RAR volumes listed in an SFV and puts them in volume order.
 * <p>
 * The SFV gives the set of volumes and the order of the archives (by first appearance of their base name). Inside
 * one archive, volumes are sorted by their number, because an SFV sorted by name lists "x.r00 .. x.r99, x.rar" while
 * the first old style volume is "x.rar". Naming schemes: "name.partN.rar", "name.rar" then "name.r00".."name.r99",
 * "name.s00".., and "name.001"..
 */
public final class VolumeOrder {

    private static final Pattern PART = Pattern.compile("(?i)(.*)\\.part(\\d+)\\.rar");
    private static final Pattern OLD_FIRST = Pattern.compile("(?i)(.*)\\.rar");
    private static final Pattern OLD_NEXT = Pattern.compile("(?i)(.*)\\.([r-z])(\\d{2})");
    private static final Pattern NUMBERED = Pattern.compile("(.*)\\.(\\d{3})");

    private VolumeOrder() {
    }

    /** @return the file names listed in an SFV, in file order (comments and malformed lines skipped) */
    public static List<String> parseSfv(byte[] sfv) {
        List<String> names = new ArrayList<>();
        String text = new String(sfv, StandardCharsets.ISO_8859_1);
        for (String line : text.split("\r\n|\n|\r")) {
            String l = line.strip();
            if (l.isEmpty() || l.startsWith(";")) {
                continue;
            }
            int space = l.lastIndexOf(' ');
            if (space <= 0) {
                continue;
            }
            String crc = l.substring(space + 1);
            if (!crc.matches("[0-9A-Fa-f]{8}")) {
                continue;
            }
            names.add(l.substring(0, space).strip());
        }
        return names;
    }

    public static boolean isRarVolume(String name) {
        return key(name) != null;
    }

    /**
     * @param sfvNames names in SFV order
     * @return the RAR volumes among them, archive by archive in order of first appearance, each in volume order
     */
    public static List<String> order(List<String> sfvNames) {
        Map<String, List<String>> archives = new LinkedHashMap<>();
        Map<String, Long> index = new LinkedHashMap<>();
        for (String name : sfvNames) {
            Object[] k = key(name);
            if (k == null || index.containsKey(name)) {
                continue;
            }
            archives.computeIfAbsent((String) k[0], b -> new ArrayList<>()).add(name);
            index.put(name, (Long) k[1]);
        }
        List<String> result = new ArrayList<>();
        for (List<String> volumes : archives.values()) {
            volumes.sort(Comparator.comparingLong(index::get));
            result.addAll(volumes);
        }
        return result;
    }

    /** @return {archive key, volume number} or null when the name is not a RAR volume name */
    private static Object[] key(String name) {
        Matcher m = PART.matcher(name);
        if (m.matches()) {
            return new Object[]{"part:" + m.group(1).toLowerCase(Locale.ROOT), Long.parseLong(m.group(2))};
        }
        m = OLD_FIRST.matcher(name);
        if (m.matches()) {
            return new Object[]{"old:" + m.group(1).toLowerCase(Locale.ROOT), -1L};
        }
        m = OLD_NEXT.matcher(name);
        if (m.matches()) {
            long letter = Character.toLowerCase(m.group(2).charAt(0)) - 'r';
            return new Object[]{"old:" + m.group(1).toLowerCase(Locale.ROOT), letter * 100 + Long.parseLong(m.group(3))};
        }
        m = NUMBERED.matcher(name);
        if (m.matches()) {
            return new Object[]{"num:" + m.group(1).toLowerCase(Locale.ROOT), Long.parseLong(m.group(2))};
        }
        return null;
    }
}
