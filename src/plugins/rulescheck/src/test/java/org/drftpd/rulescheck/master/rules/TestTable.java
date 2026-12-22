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

import java.util.Arrays;
import java.util.stream.Stream;

/**
 * One test per row, cells separated by '|'. {@code ''} is an empty cell and {@code -} a null.
 */
final class TestTable {

    interface Row {
        void test(String[] cells) throws Exception;
    }

    private TestTable() {
    }

    static Stream<DynamicTest> of(Row row, String... rows) {
        return Arrays.stream(rows).map(text -> DynamicTest.dynamicTest(text, () -> row.test(
                Arrays.stream(text.split("\\|")).map(String::trim)
                        .map(c -> c.equals("''") ? "" : c.equals("-") ? null : c).toArray(String[]::new))));
    }
}
