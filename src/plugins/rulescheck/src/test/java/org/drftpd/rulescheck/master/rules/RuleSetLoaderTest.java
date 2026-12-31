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

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class RuleSetLoaderTest {

    /** Lines 1 to 9 of a valid file; tests add or replace lines */
    private static final List<String> VALID = List.of(
            "# comment",
            "name=tv",
            "version=1",
            "bind.1=/TV/*",
            "vocab.source=WEB, HDTV",
            "rule.1.id=N1",
            "rule.1.check=name.required",
            "rule.1.classes=source",
            "");

    static RuleSet parse(String text) throws RuleFileException {
        return RuleSetLoader.parse(text.getBytes(StandardCharsets.UTF_8), "t.rules", RuleLimits.DEFAULT);
    }

    private static RuleFileException rejected(String text) {
        return assertThrows(RuleFileException.class, () -> parse(text));
    }

    private static String valid() {
        return String.join("\n", VALID) + "\n";
    }

    @Test
    void validFile() throws Exception {
        RuleSet set = parse(valid());
        assertEquals("tv", set.getName());
        assertEquals("1", set.getVersion());
        assertEquals(1, set.getRules().size());
        assertEquals(RuleAction.INFO, set.getRules().getFirst().action());
        assertEquals("name.required", set.getRules().getFirst().message(), "no message: the check type");
    }

    /** One line added as line 10 must be reported as t.rules:10 */
    @TestFactory
    Stream<DynamicTest> badLineIsReportedWithItsNumber() {
        return TestTable.of(c -> badLineIsReportedWithItsNumber(c[0], c[1]),
            "colour=red                       | unknown key 'colour'",
            "bind.x=/TV/*                     | unknown key 'bind.x'",
            "rule.01.id=N9                    | unknown key 'rule.01.id'",
            "name=other                       | duplicate key 'name' (first on line 2)",
            "just text                        | expected key=value",
            "=value                           | expected key=value",
            "anchor=season                    | unknown anchor 'season'",
            "bind.2=TV/*                      | must start with '/'",
            "bind.2=/TV/[z-a]                 | invalid glob",
            "bind.2=                          | bind.2 is empty",
            "vocab.lang=                      | vocab.lang is empty",
            "vocab.lang=FRENCH,,GERMAN        | empty item",
            "vocab.lang=._                    | only separators",
            "vocab.a b=X                      | invalid vocabulary name",
            "exempt.groups=A,                 | empty item",
            "rule.1.action=ban                | unknown rule.1.action 'ban'",
            "rule.1.message=                  | is empty",
            "rule.1.min=3                     | unknown key 'rule.1.min' for name.required",
            "rule.2.id=N2                     | rule.2.check is missing",
            "rule.2.check=name.length         | rule.2.id is missing");
    }

    private static void badLineIsReportedWithItsNumber(String line, String problem) {
        RuleFileException e = rejected(valid() + line);
        assertEquals(10, e.getLine(), e.getMessage());
        assertTrue(e.getMessage().startsWith("t.rules:10: "), e.getMessage());
        assertTrue(e.getMessage().contains(problem), e.getMessage());
    }

    /** Fields of a second rule, from line 10; the error is on the last line */
    @TestFactory
    Stream<DynamicTest> badRuleIsReportedWithItsLine() {
        return TestTable.of(c -> badRuleIsReportedWithItsLine(c[0], c[1]),
            "check=pack.volumes                            | unknown check 'pack.volumes'",
            "check=pack.count;min=1;glob=CD1/*.nfo         | '/' is not allowed",
            "check=pack.forbidden;globs=[z-a]              | invalid glob",
            "check=pack.subdirs;allowed=                   | is empty",
            "check=pack.archive;glob=*.rar;sizes=50, big   | 'big' is not a size",
            "check=pack.archive;glob=*.rar;sizes=0         | '0' is not a size",
            "check=pack.archive;glob=*.rar;max.volumes=x   | max.volumes is not a number",
            "check=media.codec;map=x264                    | 'x264' is not valid for media.codec",
            "check=media.codec;map=x264:AVC+               | 'x264:AVC+' is not valid for media.codec",
            "check=media.codec;map=x264:AVC, X264:HEVC     | 'X264' is listed twice",
            "check=media.codec;map=H.264:AVC               | contains a separator",
            "check=media.codec;map=:AVC                    | a tag is missing",
            "check=media.resolution;map=720p:1280          | '720p:1280' is not valid",
            "check=media.hdr;map=DV:dolby                  | 'DV:dolby' is not valid",
            "check=media.framerate;allowed=25, fast        | 'fast' is not a frame rate",
            "check=media.bitrate;min=2 Mb/s                | min is not a number",
            "check=media.bitrate;min=1;action=nuke         | 'nuke' is not possible for media.bitrate",
            "check=name.order;classes=source, codec        | there is no vocab.codec",
            "check=name.order;classes=source, source       | listed twice",
            "check=name.regex;pattern=(                    | invalid regular expression",
            "check=name.regex;pattern=a;mode=maybe         | unknown mode 'maybe'",
            "check=name.charset;allowed=A-Z abc            | 'abc' is not a character or a range",
            "check=name.charset;allowed=Z-A                | 'Z-A' is not a character or a range",
            "check=name.length;min=x                       | min is not a number",
            "check=name.length;max=5;min=9                 | min is greater than max",
            "check=name.unknown;allow=H.264                | contains a separator");
    }

    private static void badRuleIsReportedWithItsLine(String fields, String problem) {
        String[] lines = ("id=N2;" + fields).split(";");
        RuleFileException e = rejected(valid() + "rule.2." + String.join("\nrule.2.", lines));
        assertTrue(e.getMessage().contains(problem), e.getMessage());
        assertEquals(9 + lines.length, e.getLine(), e.getMessage());
    }

    @Test
    void ruleIdUsedTwice() {
        RuleFileException e = rejected(valid() + "rule.2.id=n1\nrule.2.check=name.length\nrule.2.min=1");
        assertEquals(10, e.getLine());
        assertTrue(e.getMessage().contains("used twice"));
    }

    @Test
    void missingParts() {
        for (String key : List.of("name", "version", "bind.1", "rule.1.classes")) {
            String text = String.join("\n", VALID.stream().filter(l -> !l.startsWith(key + "=")).toList());
            RuleFileException e = rejected(text);
            assertTrue(e.getMessage().contains(key.startsWith("bind") ? "no binding" : key + " is missing"),
                    e.getMessage());
        }
        assertTrue(rejected("name=a\nversion=1\nbind.1=/A/*").getMessage().contains("no rules"));
        assertTrue(rejected(valid() + "rule.2.id=L\nrule.2.check=name.length").getMessage()
                .contains("needs min or max"));
        assertTrue(rejected(valid() + "rule.2.id=L\nrule.2.check=pack.count\nrule.2.glob=*").getMessage()
                .contains("pack.count needs min or max"));
        assertTrue(rejected(valid() + "rule.2.id=L\nrule.2.check=pack.count\nrule.2.min=1").getMessage()
                .contains("glob is missing"));
    }

    @Test
    void limits() {
        RuleLimits limits = new RuleLimits(1, 1, 10, 50);
        assertTrue(assertThrows(RuleFileException.class, () -> RuleSetLoader.parse(
                (valid() + "rule.2.id=L\nrule.2.check=name.length\nrule.2.min=1").getBytes(StandardCharsets.UTF_8),
                "t.rules", limits)).getMessage().contains("limits.rules"));
        assertTrue(assertThrows(RuleFileException.class, () -> RuleSetLoader.parse(
                (valid() + "bind.2=/0123456789").getBytes(StandardCharsets.UTF_8), "t.rules", limits))
                .getMessage().contains("limits.regex.length"));
    }

    @Test
    void fileSizeLimitAndUnreadableFile(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("big.rules"), valid() + "#".repeat(1024));
        assertTrue(assertThrows(RuleFileException.class, () -> RuleSetLoader.load(file, "big.rules",
                new RuleLimits(1, 200, 300, 50))).getMessage().contains("limits.file.kb"));
        assertNotNull(RuleSetLoader.load(file, "big.rules", RuleLimits.DEFAULT));
        assertThrows(RuleFileException.class,
                () -> RuleSetLoader.load(dir.resolve("none.rules"), "none.rules", RuleLimits.DEFAULT));
    }

    @Test
    void notUtf8() {
        assertThrows(RuleFileException.class, () -> RuleSetLoader.parse(new byte[]{'a', '=', (byte) 0xE9},
                "t.rules", RuleLimits.DEFAULT));
    }

    @Test
    void valuesAreLiteral() throws Exception {
        // A regular expression with single backslashes, a '#' and a '='; Windows line ends and a byte order mark
        RuleSet set = parse(("\uFEFF" + valid()
                + "rule.2.id=R\nrule.2.check=name.regex\nrule.2.pattern=^\\d+#a=b$\n").replace("\n", "\r\n"));
        RegexBudget budget = new RegexBudget(1000);
        assertTrue(set.checkName("12#a=b", budget).failed().stream().noneMatch(f -> f.rule().id().equals("R")));
        assertTrue(set.checkName("dd#a=b", budget).failed().stream().anyMatch(f -> f.rule().id().equals("R")));
    }

    @Test
    void shippedExampleLoads() throws Exception {
        try (InputStream in = getClass().getResourceAsStream(
                "/master/config/plugins/rulescheck/example-tv-hd.rules.dist")) {
            RuleSet set = RuleSetLoader.parse(in.readAllBytes(), "example-tv-hd.rules.dist", RuleLimits.DEFAULT);
            RegexBudget budget = new RegexBudget(1000);
            assertEquals(List.of(), set.checkName("Some.Show.S01E02.1080p.WEB.H264-GRP", budget).failed());
            assertEquals(List.of(), set.checkName("Some.Show.S01E02.PROPER.720p.HDTV.x264-GRP", budget).failed());
            assertEquals(List.of("N1", "N2", "N3", "N4"),
                    set.checkName("Some Show.S01E02.WEB.1080p", budget).failed().stream()
                            .map(f -> f.rule().id()).toList());
        }
    }
}
