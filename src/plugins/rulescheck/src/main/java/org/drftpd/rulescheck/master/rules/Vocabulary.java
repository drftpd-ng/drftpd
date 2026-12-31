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

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The words of a rule set by class ({@code vocab.<class>=word, word}). Case is ignored. A word can contain separators
 * ({@code H.264}, {@code DDP5.1}): it then covers several tokens of the name, and the longest word wins. A word in two
 * classes belongs to the first one declared.
 */
public final class Vocabulary {

    /** A word found in a name: its class and how many tokens it covers */
    record Match(String wordClass, int tokens) {
    }

    private final Set<String> _classes = new LinkedHashSet<>();
    private final Map<String, String> _classByWord = new HashMap<>();
    private int _maxTokens = 0;

    void add(String wordClass, List<String> words) {
        _classes.add(wordClass);
        for (String word : words) {
            String[] parts = NameParser.split(word);
            _classByWord.putIfAbsent(key(List.of(parts)), wordClass);
            _maxTokens = Math.max(_maxTokens, parts.length);
        }
    }

    boolean hasClass(String wordClass) {
        return _classes.contains(wordClass);
    }

    boolean hasWord(List<String> parts) {
        return _classByWord.containsKey(key(parts));
    }

    /** @return the longest word starting at this token, null if there is none */
    Match matchAt(List<String> tokens, int start) {
        for (int n = Math.min(_maxTokens, tokens.size() - start); n > 0; n--) {
            String wordClass = _classByWord.get(key(tokens.subList(start, start + n)));
            if (wordClass != null) {
                return new Match(wordClass, n);
            }
        }
        return null;
    }

    /** @return whether the tokens end with a word that has a '-' in its last part, as WEB-DL */
    boolean endsWithDashedWord(List<String> tokens) {
        if (tokens.isEmpty() || tokens.getLast().indexOf('-') < 0) {
            return false;
        }
        for (int n = Math.min(_maxTokens, tokens.size()); n > 0; n--) {
            if (_classByWord.containsKey(key(tokens.subList(tokens.size() - n, tokens.size())))) {
                return true;
            }
        }
        return false;
    }

    private static String key(List<String> tokens) {
        return String.join(".", tokens).toLowerCase(Locale.ROOT);
    }
}
