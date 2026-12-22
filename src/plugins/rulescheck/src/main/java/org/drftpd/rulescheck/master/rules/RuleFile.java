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

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code key=value} lines of a rule file, with their line numbers.
 * <p>
 * Differences from {@link java.util.Properties}: a duplicate key is an error, and values are taken as they are written
 * (no backslash escapes, no continuation lines), so a regular expression is written {@code \d} and not {@code \\d}.
 * Spaces around keys and values are removed.
 */
final class RuleFile {

    /** A value and the line it is on */
    record Entry(String value, int line) {
    }

    private RuleFile() {
    }

    static Map<String, Entry> parse(String fileName, byte[] content) throws RuleFileException {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw new RuleFileException(fileName, 0, "not a UTF-8 text file");
        }
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        String[] lines = text.split("\r\n|\r|\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int equals = line.indexOf('=');
            if (equals <= 0) {
                throw new RuleFileException(fileName, i + 1, "expected key=value");
            }
            String key = line.substring(0, equals).trim();
            Entry previous = entries.putIfAbsent(key, new Entry(line.substring(equals + 1).trim(), i + 1));
            if (previous != null) {
                throw new RuleFileException(fileName, i + 1,
                        "duplicate key '" + key + "' (first on line " + previous.line() + ")");
            }
        }
        return entries;
    }
}
