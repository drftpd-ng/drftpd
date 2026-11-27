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
package org.drftpd.master.usermanager;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

public class NameValidatorTest {

    private static final String[] ACCEPTED = {
            "bob", "Bob_2", "a.b-c", "drftpd", "siteop", "deleted", "NoGroup", "default.user", "0day",
            "x", "A-Team", "a..b", "_ice_", "_", "__x", "x".repeat(NameValidator.MAX_LENGTH), "console", "com10", "lpt", "nullx",
    };

    private static final String[] REFUSED = {
            "", "../x", "..", ".", "a/b", "a\\b", ".hidden", "-x", "-", ".x", "=g", "!x", "*", "tb:x",
            "a\u0000b", "a\u0003b", "a\tb", "a b", " bob", "bob ", "x".repeat(NameValidator.MAX_LENGTH + 1),
            "CON", "con", "nul.x", "NUL.json", "com1", "COM9", "lpt0", "aux.tar.gz", "prn", "x.", "bob.",
            "a*b", "a?b", "a\"b", "a<b", "a>b", "a|b", "a;b", "a,b", "a@b", "a%b", "a$b", "[grp]", "\u00e9t\u00e9",
            // Unicode look-alikes and case-folding traps: full-width bob, dotted capital I, dotless i,
            // Kelvin sign; and Windows console device names
            "\uff42\uff4f\uff42", "\u0130", "\u0131", "\u212a", "\u212aelvin", "b\u0131ll", "CONIN$", "conout$",
    };

    @TestFactory
    public Stream<DynamicTest> acceptedNames() {
        return Stream.of(ACCEPTED).map(name -> DynamicTest.dynamicTest("accept '" + name + "'", () -> {
            assertTrue(NameValidator.isValid(name));
            assertDoesNotThrow(() -> NameValidator.checkUserName(name));
            assertDoesNotThrow(() -> NameValidator.checkGroupName(name));
        }));
    }

    @TestFactory
    public Stream<DynamicTest> refusedNames() {
        return Stream.of(REFUSED).map(name -> DynamicTest.dynamicTest("refuse '" + name + "'", () -> {
            assertFalse(NameValidator.isValid(name));
            assertThrows(IllegalArgumentException.class, () -> NameValidator.checkUserName(name));
            assertThrows(IllegalArgumentException.class, () -> NameValidator.checkGroupName(name));
        }));
    }

    @org.junit.jupiter.api.Test
    public void testNullRefused() {
        assertFalse(NameValidator.isValid(null));
        assertThrows(IllegalArgumentException.class, () -> NameValidator.checkUserName(null));
    }
}
