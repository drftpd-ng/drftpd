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
package org.drftpd.autonuke.master.imdb;

import org.drftpd.imdb.common.IMDBInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IMDBConfigSearchGateTest {

    private static IMDBInfo info(String source) {
        IMDBInfo info = new IMDBInfo();
        info.setSource(source);
        return info;
    }

    @Test
    void nfoDataIsAlwaysUsed() {
        assertTrue(IMDBConfig.usable(info(null), false));
        assertTrue(IMDBConfig.usable(info(IMDBInfo.SOURCE_NFO), false));
    }

    @Test
    void searchDataIsIgnoredUnlessAllowed() {
        assertFalse(IMDBConfig.usable(info(IMDBInfo.SOURCE_SEARCH), false));
        assertTrue(IMDBConfig.usable(info(IMDBInfo.SOURCE_SEARCH), true));
    }

    @Test
    void settingFailsClosed() {
        assertFalse(IMDBConfig.parseAllowSearch("", 1));
        assertFalse(IMDBConfig.parseAllowSearch(null, 1));
        assertFalse(IMDBConfig.parseAllowSearch("false", 1));
        assertFalse(IMDBConfig.parseAllowSearch("yes", 1));
        assertFalse(IMDBConfig.parseAllowSearch("1", 1));
        assertTrue(IMDBConfig.parseAllowSearch("true", 1));
        assertTrue(IMDBConfig.parseAllowSearch(" TRUE ", 1));
    }
}
