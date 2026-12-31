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
package org.drftpd.traffic.master;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActivateAtTest {

    private static int parse(String v) {
        return ActivateAt.parse(v, "1.activateat", "Slow");
    }

    @Test
    void validValuesAreParsed() {
        assertEquals(1, parse("1"));
        assertEquals(50, parse(" 50 "));
        assertEquals(100, parse("100"));
    }

    @Test
    void missingOrBlankIsOff() {
        assertEquals(ActivateAt.OFF, parse(null));
        assertEquals(ActivateAt.OFF, parse("  "));
    }

    @Test
    void invalidValuesAreIgnored() {
        for (String bad : new String[]{"0", "-5", "101", "abc", "50%", "12.5", "99999999999"}) {
            assertEquals(ActivateAt.OFF, parse(bad), bad);
        }
    }

    @Test
    void notConfiguredAlwaysActsAndNeverLooksUp() {
        AtomicInteger calls = new AtomicInteger();
        assertTrue(ActivateAt.shouldAct(ActivateAt.OFF, () -> {
            calls.incrementAndGet();
            return new int[]{0, 10};
        }));
        assertEquals(0, calls.get());
    }

    @Test
    void belowThresholdDoesNotAct() {
        assertFalse(ActivateAt.shouldAct(50, () -> new int[]{4, 10}));
        assertFalse(ActivateAt.shouldAct(100, () -> new int[]{9, 10}));
        assertFalse(ActivateAt.shouldAct(34, () -> new int[]{1, 3}));
        assertFalse(ActivateAt.shouldAct(1, () -> new int[]{0, 10}));
    }

    @Test
    void atOrAboveThresholdActs() {
        assertTrue(ActivateAt.shouldAct(50, () -> new int[]{5, 10}));
        assertTrue(ActivateAt.shouldAct(50, () -> new int[]{10, 10}));
        assertTrue(ActivateAt.shouldAct(100, () -> new int[]{10, 10}));
        assertTrue(ActivateAt.shouldAct(33, () -> new int[]{1, 3}));
    }

    @Test
    void unknownCompletenessActsAsToday() {
        assertTrue(ActivateAt.shouldAct(80, () -> null));
        assertTrue(ActivateAt.shouldAct(80, () -> new int[]{0, 0}));
        assertTrue(ActivateAt.shouldAct(80, () -> {
            throw new IllegalStateException("sfv unreadable");
        }));
        assertTrue(ActivateAt.shouldAct(80, () -> {
            throw new NoClassDefFoundError("zipscript missing");
        }));
    }

    private static ActivateAt.FileInfo f(String name, long size, boolean uploading) {
        return new ActivateAt.FileInfo(name, size, uploading);
    }

    @Test
    void uploadingEmptyAndForeignFilesAreNotPresent() {
        int[] r = ActivateAt.countPresent(List.of("a.rar", "b.rar", "c.rar", "d.rar"), List.of(
                f("a.rar", 100, false),
                f("B.RAR", 100, false),
                f("c.rar", 100, true),
                f("d.rar", 0, false),
                f("other.nfo", 100, false)));
        assertEquals(2, r[0]);
        assertEquals(4, r[1]);
        assertFalse(ActivateAt.shouldAct(75, () -> r));
        assertTrue(ActivateAt.shouldAct(50, () -> r));
    }

    @Test
    void transferredFileIsNeverPresent() {
        // The slow transfer event comes after the transfer stopped: the file is no longer uploading.
        List<String> sfv = List.of("f01.rar", "f02.rar", "f03.rar", "f04.rar", "f05.rar",
                "f06.rar", "f07.rar", "f08.rar", "f09.rar", "f10.rar");
        List<ActivateAt.FileInfo> files = List.of(f("f01.rar", 100, false), f("f02.rar", 100, false),
                f("f03.rar", 100, false), f("f04.rar", 100, false), f("f05.rar", 100, false));
        int[] r = ActivateAt.countPresent(sfv, files, "F05.rar");
        assertEquals(4, r[0]);
        assertEquals(10, r[1]);
        assertFalse(ActivateAt.shouldAct(50, () -> r));
        assertEquals(5, ActivateAt.countPresent(sfv, files)[0]);
    }

    @Test
    void duplicateNamesCountOnce() {
        int[] r = ActivateAt.countPresent(List.of("a.rar", "A.rar"), List.of(f("a.rar", 1, false)));
        assertEquals(1, r[0]);
        assertEquals(1, r[1]);
    }
}
