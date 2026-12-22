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

/**
 * @author mog
 * @version $Id$
 */
@SuppressWarnings("serial")
public class SFVInfo implements Serializable {

    public static final Key<SFVInfo> SFVINFO = new Key<>(SFVInfo.class, "sfv");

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
            String line;
            while ((line = in.readLine()) != null) {
                parseLine(line, entries);
            }
        }
        SFVInfo tmp = new SFVInfo();
        tmp.setEntries(entries);
        return tmp;
    }

    private static void parseLine(String rawLine, CaseInsensitiveTreeMap<String, Long> entries) {
        // a byte order mark can only be on the first line, strip() does not remove it
        String line = (rawLine.startsWith("\uFEFF") ? rawLine.substring(1) : rawLine).strip();
        if (line.isEmpty() || line.charAt(0) == ';') {
            return;
        }
        int separator = line.length() - 1;
        while (separator >= 0 && !isBlank(line.charAt(separator))) {
            separator--;
        }
        if (separator < 0) {
            return;
        }
        String checkSumString = line.substring(separator + 1);
        String fileName = line.substring(0, separator).stripTrailing();
        // Free text can end with a short word that happens to be hexadecimal ("made by abc"), so a name with
        // spaces needs a full CRC. Without spaces, shorter ones (no leading zeros) are accepted as before.
        if (fileName.chars().anyMatch(SFVInfo::isBlank) && checkSumString.length() != CRC_LENGTH) {
            return;
        }
        try {
            entries.put(fileName, Long.valueOf(checkSumString, 16));
        } catch (NumberFormatException e) {
            // not an entry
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
