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
package org.drftpd.common.util;

import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class GlobPatternTest {

    private static void matches(String glob, String... texts) {
        for (String text : texts) {
            assertTrue(GlobPattern.matches(glob, text), glob + " should match " + text);
        }
    }

    private static void differs(String glob, String... texts) {
        for (String text : texts) {
            assertFalse(GlobPattern.matches(glob, text), glob + " should not match " + text);
        }
    }

    @Test
    public void starMatchesAnythingAlsoNothingAndSlashes() {
        matches("*", "", "a", "/a/b/c");
        matches("/mp3/*", "/mp3/", "/mp3/a", "/mp3/a/b.mp3");
        differs("/mp3/*", "/mp3", "/xmp3/a", "/MP3/a");
        matches("*.nfo", ".nfo", "a.nfo");
        differs("*.nfo", "a.nfo2", "anfo");
    }

    @Test
    public void questionMarkMatchesExactlyOneCharacter() {
        matches("a?c", "abc", "a/c", "a?c");
        differs("a?c", "ac", "abbc");
    }

    @Test
    public void lineBreaksNeedDotall() {
        differs("a*b", "a\nb");
        differs("a?b", "a\nb");
        assertTrue(GlobPattern.compile("a*b", Pattern.DOTALL).matcher("a\nb").matches());
    }

    @Test
    public void sets() {
        matches("[abc]x", "ax", "cx");
        differs("[abc]x", "dx", "x", "abx");
        matches("cd[0-9]", "cd1");
        differs("cd[0-9]", "cda", "cd10");
        matches("[!0-9]*", "abc");
        differs("[!0-9]*", "1bc", "");
        matches("[^ab]", "c");
        differs("[^ab]", "a");
        matches("[a!^]", "a", "!", "^");
        matches("[*?.]", "*", "?", ".");
        differs("[*?.]", "a", "");
    }

    @Test
    public void setsInsideSets() {
        matches("[a[!b]]", "a", "c");
        differs("[a[!b]]", "b");
        matches("[a-z&&[^b]]", "a");
        differs("[a-z&&[^b]]", "b", "1");
        matches("[a[]*]]", "a", "]", "*");
        differs("[a[]*]]", "b");
    }

    @Test
    public void bracketRightAfterTheOpeningOneBelongsToTheSet() {
        matches("[]a]", "]", "a");
        differs("[]a]", "b");
        matches("[!]]", "a");
        differs("[!]]", "]");
        matches("[!]*]", "a", ".");
        differs("[!]*]", "]", "*");
        matches("a]b", "a]b");
    }

    @Test
    public void backslashEscapesWildcardsOnly() {
        matches("\\*\\?\\[a\\]", "*?[a]");
        differs("\\*", "a", "\\*");
        matches("[a\\]b]", "a", "]", "b");
        matches("a\\b", "a\\b");
        matches("\\d", "\\d");
        differs("\\d", "1");
        matches("[\\d]", "\\", "d");
        differs("[\\d]", "1");
        matches("a\\", "a\\");
        matches("\\Q*\\E", "\\Qx\\E");
    }

    @Test
    public void regexCharactersStandForThemselves() {
        String text = "a.b+c(d)|{e}^$#&~-,=!<>:";
        matches(text, text);
        differs("a.b", "axb");
        differs("a|b", "a", "b");
        matches("(?i)a", "(xi)a");
        differs("(?i)a", "A");
    }

    @Test
    public void flagsArePassedOn() {
        assertEquals(0, GlobPattern.compile("a").flags());
        assertTrue(GlobPattern.compile("*.NFO", Pattern.CASE_INSENSITIVE).matcher("a.nfo").matches());
    }

    @Test
    public void brokenSetsAreRefused() {
        for (String glob : new String[]{"[", "a[", "[abc", "[]", "[!]", "[!", "[a\\]", "[z-a]"}) {
            assertThrows(PatternSyntaxException.class, () -> GlobPattern.compile(glob), glob);
        }
    }

    @Test
    public void hostMasks() {
        matches("192.168.*", "192.168.1.20");
        differs("192.168.*", "192.1680.1.1", "1921168.1.1");
        matches("2001:db8:*", "2001:db8:0:0:0:0:0:1");
        matches("*.example.org", "host.example.org");
        differs("*.example.org", "example.org", "hostXexample.org");
    }
}
