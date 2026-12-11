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
package org.drftpd.imdb.master;

import org.drftpd.imdb.common.IMDBInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IMDBPrintThreadGateTest {

    private static IMDBInfo info(String source, Integer score) {
        IMDBInfo info = new IMDBInfo();
        info.setSource(source);
        info.setScore(score);
        return info;
    }

    @Test
    void nfoUploadAnnouncesOnlyNewNfoData() {
        // Before 5.0: any data was announced, all data came from an NFO
        assertTrue(IMDBPrintThread.announceable(info(null, null), false));
        assertTrue(IMDBPrintThread.announceable(info(IMDBInfo.SOURCE_NFO, null), false));
        // Found by search: announced on MKD already
        assertFalse(IMDBPrintThread.announceable(info(IMDBInfo.SOURCE_SEARCH, 100), false));
        // NFO confirming the search result keeps the score: announced already
        assertFalse(IMDBPrintThread.announceable(info(IMDBInfo.SOURCE_NFO, 100), false));
        assertFalse(IMDBPrintThread.announceable(null, false));
    }

    @Test
    void preAnnouncesAnyData() {
        assertTrue(IMDBPrintThread.announceable(info(null, null), true));
        assertTrue(IMDBPrintThread.announceable(info(IMDBInfo.SOURCE_SEARCH, 100), true));
        assertTrue(IMDBPrintThread.announceable(info(IMDBInfo.SOURCE_NFO, 100), true));
        assertFalse(IMDBPrintThread.announceable(null, true));
    }

    @Test
    void waitsTwentySecondsOrLongerWhileTheNfoIsPending() {
        assertTrue(IMDBPrintThread.keepWaiting(19, false));
        assertFalse(IMDBPrintThread.keepWaiting(20, false));
        assertTrue(IMDBPrintThread.keepWaiting(20, true));
        assertTrue(IMDBPrintThread.keepWaiting(119, true));
        assertFalse(IMDBPrintThread.keepWaiting(120, true));
    }
}
