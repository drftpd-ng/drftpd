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
package org.drftpd.imdb.master.search;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Normalises titles so that a release name and a search hit can be compared:
 * case, accents, punctuation, '&amp;' versus 'and' and a leading 'The' are ignored.
 */
public final class TitleNormalizer {

    private TitleNormalizer() {
    }

    public static String normalize(String title) {
        if (title == null) {
            return "";
        }
        String s = Normalizer.normalize(title, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        s = s.toLowerCase(Locale.ROOT);
        s = s.replace("&", " and ");
        // Release names drop apostrophes: Schindler's -> Schindlers
        s = s.replaceAll("['’`]", "");
        s = s.replaceAll("[^a-z0-9]+", " ").trim();
        if (s.startsWith("the ")) {
            s = s.substring(4);
        }
        return s;
    }

    /**
     * Equal normalised titles, also when only the spacing differs: release names write d'Amelie as
     * d.Amelie and Schindler's as Schindlers.
     */
    public static boolean sameTitle(String a, String b) {
        String na = normalize(a).replace(" ", "");
        return !na.isEmpty() && na.equals(normalize(b).replace(" ", ""));
    }

    /**
     * @return the share of distinct words the two normalised titles have in common (0.0 - 1.0)
     */
    public static double similarity(String a, String b) {
        Set<String> wa = words(normalize(a));
        Set<String> wb = words(normalize(b));
        if (wa.isEmpty() || wb.isEmpty()) {
            return 0.0;
        }
        Set<String> union = new HashSet<>(wa);
        union.addAll(wb);
        wa.retainAll(wb);
        return (double) wa.size() / union.size();
    }

    private static Set<String> words(String normalized) {
        Set<String> set = new HashSet<>();
        if (!normalized.isEmpty()) {
            set.addAll(Arrays.asList(normalized.split(" ")));
        }
        return set;
    }
}
