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

import org.drftpd.rulescheck.master.rules.ReleaseFiles.Entry;
import org.drftpd.rulescheck.master.rules.ReleaseFiles.Folder;
import org.drftpd.rulescheck.master.rules.RuleSet.Findings;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class PackCheckTest {

    private static final int MIB = 1024 * 1024;

    /** {@code a.rar:50} is a file of 50 MiB, {@code a.rar:50b} of 50 bytes; {@code CD1/a.rar} is in a subdirectory */
    private static Folder release(String files) {
        Folder root = new Folder("", "Rel-GRP", new ArrayList<>(), new ArrayList<>());
        for (String file : files.split("\\s+")) {
            String[] path = file.split("/");
            Folder folder = root;
            for (String name : Arrays.copyOf(path, path.length - 1)) {
                Folder parent = folder;
                folder = parent.folders().stream().filter(f -> f.name().equals(name)).findFirst().orElse(null);
                if (folder == null) {
                    folder = new Folder((parent.path().isEmpty() ? "" : parent.path() + "/") + name, name,
                            new ArrayList<>(), new ArrayList<>());
                    parent.folders().add(folder);
                }
            }
            String[] nameAndSize = path[path.length - 1].split(":");
            String size = nameAndSize.length > 1 ? nameAndSize[1] : "1b";
            if (!nameAndSize[0].isEmpty() && !file.endsWith("/")) {
                folder.files().add(new Entry(nameAndSize[0], size.endsWith("b")
                        ? Long.parseLong(size.substring(0, size.length() - 1)) : Long.parseLong(size) * MIB));
            }
        }
        return root;
    }

    private static Findings check(String rule, String files, String uncertain) throws RuleFileException {
        RuleSet set = RuleSetLoaderTest.parse("name=t\nversion=1\nbind.1=/T/*\nexempt.groups=TRUSTED\n"
                + "rule.1.id=P\nrule.1.check=" + rule.replace(";", "\nrule.1."));
        return set.checkPack("Rel-GRP", new ReleaseFiles(release(files), uncertain), new RegexBudget(1000));
    }

    @TestFactory
    Stream<DynamicTest> checks() {
        return TestTable.of(c -> {
            Findings result = check(c[0], c[1], null);
            assertEquals(List.of(), result.unknown());
            assertEquals(c[2] == null ? List.of() : List.of(c[2]),
                    result.failed().stream().map(RuleSet.Finding::detail).toList());
        },
            "pack.count;glob=*.nfo;min=1;max=1 | a.nfo a.rar            | -",
            "pack.count;glob=*.nfo;min=1;max=1 | A.NFO                  | -",
            "pack.count;glob=*.nfo;min=1;max=1 | a.rar CD1/a.nfo        | 0 *.nfo, at least 1 expected",
            "pack.count;glob=*.nfo;min=1;max=1 | a.nfo b.nfo            | 2 *.nfo, at most 1 allowed",
            "pack.subdir.count;subdir=sample;glob=*.mkv *.avi;min=1 | Sample/a.mkv | -",
            "pack.subdir.count;subdir=sample;glob=*.mkv;min=1 | a.mkv    | 0 *.mkv in sample, at least 1 expected",
            "pack.subdir.count;subdir=sample;glob=*.mkv;max=1 | a.mkv    | -",
            "pack.subdir.count;subdir=CD[1-9];glob=*.sfv;max=1 | CD1/a.sfv CD2/b.sfv | 2 *.sfv in CD[1-9], at most 1 allowed",
            "pack.forbidden;globs=*.exe *.url  | a.nfo exe.nfo          | -",
            "pack.forbidden;globs=*.exe *.url  | a.url CD1/x/B.EXE      | found: a.url, CD1/x/B.EXE",
            "pack.forbidden;globs=*.a          | 1.a 2.a 3.a 4.a 5.a 6.a 7.a | found: 1.a, 2.a, 3.a, 4.a, 5.a +2 more",
            "pack.subdirs;allowed=Sample CD[1-9] | sample/a CD1/Deep/a  | -",
            "pack.subdirs;allowed=Sample CD[1-9] | CD10/a Extras/b      | not allowed: CD10, Extras");
    }

    @TestFactory
    Stream<DynamicTest> archives() {
        String rule = "pack.archive;glob=*.rar *.[r-z][0-9][0-9] *.[0-9][0-9][0-9] *.zip;sizes=50, 100, 15000000B;max.volumes=4";
        return TestTable.of(c -> {
            Findings result = check(rule, c[0], null);
            assertEquals(List.of(), result.unknown());
            assertEquals(c[1] == null ? List.of() : List.of(c[1]),
                    result.failed().stream().map(RuleSet.Finding::detail).toList());
        },
            "a.nfo                                        | -",
            "a.rar:50 a.r00:50 a.r01:3                    | -",
            // .rar is the first volume: here the last one is .r01
            "a.r00:50 a.r01:3 a.rar:50                    | -",
            "a.r01:50 a.r00:3 a.rar:50                    | sizes differ: a.rar has 52428800 bytes, a.r00 has 3145728",
            "a.r99:50 a.s00:3 a.rar:50                    | -",
            "a.part2.rar:50 a.part10.rar:3 a.part1.rar:50 | -",
            "a.001:100 a.002:100 a.003:1                  | -",
            "a.rar:15000000b a.r00:15000000b a.r01:9b     | -",
            "a.rar:20 a.r00:20 a.r01:3                    | volumes of 20971520 bytes are not allowed (a.rar)",
            "a.rar:50 a.r00:51                            | the last volume a.r00 is larger than the others",
            "a.rar:3                                      | -",
            "a.rar:101                                    | a.rar has 105906176 bytes, larger than allowed",
            "a.rar:50 a.r00:50 a.r01:50 a.r02:50 a.r03:50 | a.rar has 5 volumes, at most 4 allowed",
            // each set on its own: another base name, another directory
            "a.rar:50 a.r00:3 CD2/a.rar:100 CD2/a.r00:7 Subs/s.rar:1 | -",
            "CD1/a.rar:50 CD1/a.r00:3 CD2/b.rar:9 CD2/b.r00:3 | volumes of 9437184 bytes are not allowed (b.rar)",
            "g01.zip:2 g02.zip:1 g03.zip:2 g04.zip:1 g05.zip:1 | -");
    }

    @Test
    void anUncertainListingGivesNoResult() throws Exception {
        Findings result = check("pack.count;glob=*.nfo;min=1", "a.rar", "an upload is running");
        assertEquals(List.of(), result.failed());
        assertEquals("an upload is running", result.unknown().getFirst().detail());
    }

    @Test
    void aSlowGlobGivesNoResult() throws Exception {
        String slow = "*a".repeat(60);
        RuleSet set = RuleSetLoaderTest.parse("name=t\nversion=1\nbind.1=/T/*\nrule.1.id=P\n"
                + "rule.1.check=pack.forbidden\nrule.1.globs=" + slow + "b");
        Findings result = set.checkPack("Rel-GRP", new ReleaseFiles(release("a".repeat(400)), null),
                new RegexBudget(20));
        assertEquals(List.of(), result.failed());
        assertEquals(1, result.unknown().size());
    }

    @Test
    void stagesRunOnlyTheirRules() throws Exception {
        RuleSet set = RuleSetLoaderTest.parse("name=t\nversion=1\nbind.1=/T/*\nrule.1.id=N\nrule.1.check=name.group\n"
                + "rule.2.id=P\nrule.2.check=pack.count\nrule.2.glob=*\nrule.2.min=1\nexempt.groups=TRUSTED\n");
        ReleaseFiles empty = new ReleaseFiles(release("CD1/x"), null);
        assertEquals(List.of("N"), set.checkName("Rel", new RegexBudget(1000)).failed().stream()
                .map(f -> f.rule().id()).toList());
        assertEquals(List.of("P"), set.checkPack("Rel", empty, new RegexBudget(1000)).failed().stream()
                .map(f -> f.rule().id()).toList());
        assertTrue(set.checkPack("Rel-TRUSTED", empty, new RegexBudget(1000)).exempt());
    }
}
