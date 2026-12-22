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

import org.drftpd.rulescheck.master.rules.RuleSet.NameResult;
import org.drftpd.rulescheck.master.rules.RuleSetRegistry.Slot;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Each check type, bindings and reloads */
class RuleSetTest {

    private static final String HEAD = """
            name=%s
            version=%s
            bind.1=%s
            anchor=episode
            exempt.groups=TRUSTED, Other
            vocab.lang=FRENCH, GERMAN
            vocab.resolution=720p, 1080p
            vocab.source=WEB, HDTV
            rule.1.id=R
            rule.1.%s
            """;

    private static RuleSet set(String name, String version, String bind, String fields) throws RuleFileException {
        return RuleSetLoaderTest.parse(HEAD.formatted(name, version, bind, fields.replace(";", "\nrule.1.")));
    }

    private static NameResult check(String fields, String name) throws RuleFileException {
        return set("t", "1", "/TV/*", fields).checkName(name, new RegexBudget(1000));
    }

    /** An empty detail: the rule passes */
    @TestFactory
    Stream<DynamicTest> checks() {
        return TestTable.of(c -> checks(c[0], c[1], c[2]),
            "check=name.required;classes=resolution, source | A.S01E01.720p.WEB-G         | ''",
            "check=name.required;classes=resolution, source | A.S01E01-G                  | missing: resolution, source",
            "check=name.required;classes=source             | A.720p.WEB-G                | no episode (S01E02, S01, 1x02 or a date) in the name",
            "check=name.unique;classes=source, resolution   | A.S01E01.720p.WEB-G         | ''",
            "check=name.unique;classes=source, resolution   | A.S01E01.720p.WEB.HDTV.web-G | more than one source (WEB HDTV web)",
            "check=name.unique;classes=source               | A.S01E01.720p.1080p-G       | ''",
            "check=name.order;classes=lang, resolution      | A.S01E01.FRENCH.X.720p-G    | ''",
            "check=name.order;classes=lang, resolution      | A.S01E01.720p-G             | ''",
            "check=name.order;classes=lang, resolution      | A.S01E01.720p.FRENCH-G      | lang (FRENCH) must come before resolution (720p)",
            "check=name.unknown;allow=x264                  | An.Odd.Show.S01E01.720p.X264-G | ''",
            "check=name.unknown                             | A.S01E01.Foo.720p.Bar-G     | unknown: Foo, Bar",
            "check=name.charset;allowed=A-Z 0-9 . -         | A.S01-G                     | ''",
            "check=name.charset;allowed=A-Z 0-9 .           | A b.S01-G                   | not allowed: space - b",
            "check=name.length;min=3;max=5                  | 12345                       | ''",
            "check=name.length;min=3                        | 12                          | 2 characters, at least 3 expected",
            "check=name.length;max=5                        | 123456                      | 6 characters, at most 5 allowed",
            "check=name.group                               | A.S01-G                     | ''",
            "check=name.group                               | A.S01                       | no -GROUP at the end",
            "check=name.group;pattern=^[A-Z]{2,}$           | A.S01-G                     | group: G",
            "check=name.regex;pattern=^A                    | A.S01                       | ''",
            "check=name.regex;pattern=^a                    | A.S01                       | does not match the required pattern",
            "check=name.regex;pattern=(?i)cam;mode=reject   | A.CAM-G                     | matches a rejected pattern",
            "check=name.regex;pattern=(?i)cam;mode=reject   | A.WEB-G                     | ''");
    }

    private static void checks(String fields, String name, String detail) throws Exception {
        NameResult result = check(fields, name);
        assertEquals(detail.isEmpty() ? List.of() : List.of(detail),
                result.failed().stream().map(RuleSet.Finding::detail).toList());
        assertEquals(List.of(), result.unknown());
    }

    @TestFactory
    Stream<DynamicTest> withoutAnchorTagChecksGiveNoResult() {
        return TestTable.of(c -> withoutAnchorTagChecksGiveNoResult(c[0]),
            "check=name.unique;classes=source",
            "check=name.order;classes=lang, source",
            "check=name.unknown");
    }

    private static void withoutAnchorTagChecksGiveNoResult(String fields) throws Exception {
        NameResult result = check(fields, "Not.An.Episode-G");
        assertEquals(List.of(), result.failed());
        assertEquals(1, result.unknown().size());
    }

    @Test
    void exemptGroups() throws Exception {
        assertTrue(check("check=name.length;max=1", "A.S01-trusted").exempt());
        assertEquals(List.of(), check("check=name.length;max=1", "A.S01-trusted").failed());
        assertFalse(check("check=name.length;max=1", "A.S01-G").exempt());
    }

    @Test
    void catastrophicRegexIsStoppedAndIsNotAFailure() throws Exception {
        for (String mode : List.of("match", "reject")) {
            RuleSet set = set("t", "1", "/TV/*", "check=name.regex;pattern=^(a|aa)+\\1!!$;mode=" + mode);
            long start = System.nanoTime();
            NameResult result = set.checkName("a".repeat(60) + "!", new RegexBudget(50));
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertEquals(List.of(), result.failed());
            assertEquals(1, result.unknown().size());
            assertTrue(millis < 5000, millis + " ms");
        }
    }

    @Test
    void theWholeCheckHasATimeLimitToo() throws Exception {
        StringBuilder text = new StringBuilder("name=t\nversion=1\nbind.1=/TV/*\n");
        for (int i = 1; i <= 200; i++) {
            text.append("rule.%1$d.id=R%1$d\nrule.%1$d.check=name.regex\nrule.%1$d.pattern=^(a|aa)+\\1!!$\n".formatted(i));
        }
        RuleSet set = RuleSetLoaderTest.parse(text.toString());
        long start = System.nanoTime();
        assertEquals(200, set.checkName("a".repeat(60) + "!", new RegexBudget(20)).unknown().size());
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis < 3000, "200 rules of 20 ms took " + millis + " ms");
    }

    @Test
    void tooLongForARegex() throws Exception {
        assertEquals(1, check("check=name.regex;pattern=a", "a".repeat(513)).unknown().size());
    }

    private static RuleSet find(RuleSetRegistry registry, String path) throws Exception {
        return registry.find(path, new RegexBudget(1000));
    }

    @Test
    void firstMatchingBindingWins() throws Exception {
        Map<String, RuleSet> files = new HashMap<>();
        files.put("a.rules", set("a", "1", "/TV/HD/*", "check=name.group"));
        files.put("b.rules", set("b", "1", "/TV/*", "check=name.group"));
        RuleSetRegistry registry = RuleSetRegistry.EMPTY.reload(List.of("a.rules", "b.rules"), files::get);
        assertEquals("a", find(registry, "/TV/HD/Rel-G").getName());
        assertEquals("b", find(registry, "/TV/SD/Rel-G").getName());
        assertEquals("b", find(registry, "/TV").getName(), "the section itself, as in perms.conf");
        assertNull(find(registry, "/MP3/Rel-G"));
        registry = RuleSetRegistry.EMPTY.reload(List.of("b.rules", "a.rules"), files::get);
        assertEquals("b", find(registry, "/TV/HD/Rel-G").getName());
    }

    @Test
    void aRejectedFileKeepsItsLastGoodVersion() throws Exception {
        RuleSet v1 = set("a", "1", "/TV/*", "check=name.group");
        RuleSet v2 = set("a", "2", "/TV/*", "check=name.group");
        RuleSet other = set("b", "1", "/MP3/*", "check=name.group");
        RuleSetRegistry.Source broken = file -> {
            if (file.equals("a.rules")) {
                throw new RuleFileException(file, 7, "broken");
            }
            return other;
        };
        List<String> files = List.of("a.rules", "b.rules");

        // Broken at startup: disabled, the other one works
        RuleSetRegistry registry = RuleSetRegistry.EMPTY.reload(files, broken);
        assertNull(find(registry, "/TV/Rel-G"));
        assertSame(other, find(registry, "/MP3/Rel-G"));
        assertEquals("a.rules:7: broken", registry.getSlots().getFirst().error().getMessage());

        // Loaded, then broken twice: version 1 stays
        registry = registry.reload(files, f -> f.equals("a.rules") ? v1 : other);
        assertNull(registry.getSlots().getFirst().error());
        registry = registry.reload(files, broken).reload(files, broken);
        assertSame(v1, find(registry, "/TV/Rel-G"));
        Slot slot = registry.getSlots().getFirst();
        assertSame(v1, slot.ruleSet());
        assertNotNull(slot.error());

        // Fixed: version 2. No longer listed: gone
        registry = registry.reload(files, f -> f.equals("a.rules") ? v2 : other);
        assertSame(v2, find(registry, "/TV/Rel-G"));
        assertNull(find(registry.reload(List.of("b.rules"), broken), "/TV/Rel-G"));
    }
}
