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
package org.drftpd.zipscript.common.sfv;

import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.vfs.CaseInsensitiveTreeMap;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Serializable;
import java.util.Map;

/**
 * @author mog
 * @version $Id$
 */
@SuppressWarnings("serial")
public class SFVInfo implements Serializable {

    public static final Key<SFVInfo> SFVINFO = new Key<>(SFVInfo.class, "sfv");

    /**
     * Second argument of the "sfvFile" slave command to check the SFV with {@link #findProblem}. Older slaves
     * ignore it and answer as if the SFV was fine.
     */
    public static final String STRICT = "strict";

    /** Start of the message of the IOException a slave answers with when the strict check fails. */
    public static final String STRICT_FAILED = "Invalid SFV: ";

    private static final int CRC_LENGTH = 8;

    private CaseInsensitiveTreeMap<String, Long> _entries = null;
    private String _sfvFileName = null;
    private long _checksum = 0L;

    /**
     * Constructor for SFVInfo
     */
    public SFVInfo() {

    }

    /**
     * Reads an SFV: one "name crc" entry per line, the CRC being the last field, so the name may contain spaces.
     * Fields may be separated by several spaces or tabs. Comments (;) and lines that are not an entry are skipped.
     */
    public static SFVInfo importSFVInfoFromFile(BufferedReader in) throws IOException {
        CaseInsensitiveTreeMap<String, Long> entries = new CaseInsensitiveTreeMap<>();
        try (in) {
            String rawLine;
            while ((rawLine = in.readLine()) != null) {
                String line = clean(rawLine);
                Map.Entry<String, Long> entry = isIgnored(line) ? null : parseLine(line);
                if (entry != null) {
                    entries.put(entry.getKey(), entry.getValue());
                }
            }
        }
        SFVInfo tmp = new SFVInfo();
        tmp.setEntries(entries);
        return tmp;
    }

    /**
     * Strict check of an SFV, for sfv.strict in zipscript.conf.
     *
     * @return the first problem found, or null: a line that is neither a comment nor "name crc" with a CRC of 8
     * hex digits, a file name with a path, two different CRCs for the same name, or no entry at all
     */
    public static String findProblem(BufferedReader in) throws IOException {
        CaseInsensitiveTreeMap<String, Long> entries = new CaseInsensitiveTreeMap<>();
        String rawLine;
        for (int number = 1; (rawLine = in.readLine()) != null; number++) {
            String line = clean(rawLine);
            if (isIgnored(line)) {
                continue;
            }
            Map.Entry<String, Long> entry = parseLine(line);
            if (entry == null || !line.matches(".*[ \\t][0-9a-fA-F]{8}")) {
                return "line " + number + " is not a file name and a CRC";
            }
            String name = entry.getKey();
            if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
                return "line " + number + " has a path in the file name";
            }
            Long previous = entries.put(name, entry.getValue());
            if (previous != null && !previous.equals(entry.getValue())) {
                return "line " + number + " has a second CRC for " + name;
            }
        }
        return entries.isEmpty() ? "no entries" : null;
    }

    private static String clean(String line) {
        // a byte order mark can only be on the first line, strip() does not remove it
        return (line.startsWith("\uFEFF") ? line.substring(1) : line).strip();
    }

    private static boolean isIgnored(String line) {
        return line.isEmpty() || line.charAt(0) == ';';
    }

    /**
     * @param line a line without surrounding whitespace, not a comment
     * @return file name and CRC, or null if the line is not an entry
     */
    private static Map.Entry<String, Long> parseLine(String line) {
        int separator = line.length() - 1;
        while (separator >= 0 && !isBlank(line.charAt(separator))) {
            separator--;
        }
        if (separator < 0) {
            return null;
        }
        String checkSumString = line.substring(separator + 1);
        String fileName = line.substring(0, separator).stripTrailing();
        // Free text can end with a short word that happens to be hexadecimal ("made by abc"), so a name with
        // spaces needs a full CRC. Without spaces, shorter ones (no leading zeros) are accepted as before.
        if (fileName.chars().anyMatch(SFVInfo::isBlank) && checkSumString.length() != CRC_LENGTH) {
            return null;
        }
        try {
            return Map.entry(fileName, Long.valueOf(checkSumString, 16));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isBlank(int c) {
        return c == ' ' || c == '\t';
    }

    public String getSFVFileName() {
        return _sfvFileName;
    }

    public void setSFVFileName(String name) {
        _sfvFileName = name;
    }

    public CaseInsensitiveTreeMap<String, Long> getEntries() {
        return _entries;
    }

    public void setEntries(CaseInsensitiveTreeMap<String, Long> entries) {
        _entries = entries;
    }

    public int getSize() {
        return _entries.size();
    }

    public long getChecksum() {
        return _checksum;
    }

    public void setChecksum(long value) {
        _checksum = value;
    }
}
