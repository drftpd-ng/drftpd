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
package org.drftpd.slave;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SlavePassiveListenerTimeoutTest {
    @Test
    void defaultIsDisabled() {
        assertEquals(0, Slave.DEFAULT_PASSIVE_LISTENER_TIMEOUT_SECONDS);
    }

    @Test
    void missingBlankOrZeroDisablesExpiry() {
        assertEquals(0, Slave.parsePassiveListenerTimeout(null));
        assertEquals(0, Slave.parsePassiveListenerTimeout(""));
        assertEquals(0, Slave.parsePassiveListenerTimeout("  "));
        assertEquals(0, Slave.parsePassiveListenerTimeout("0"));
        assertEquals(0, Slave.parsePassiveListenerTimeout(" 0 "));
    }

    @Test
    void validValuesAreUsedAndTrimmed() {
        assertEquals(30, Slave.parsePassiveListenerTimeout("30"));
        assertEquals(180, Slave.parsePassiveListenerTimeout("180"));
        assertEquals(600, Slave.parsePassiveListenerTimeout(" 600 "));
        assertEquals(3600, Slave.parsePassiveListenerTimeout("3600"));
    }

    @Test
    void invalidOrOutOfRangeValuesDisableExpiry() {
        assertEquals(0, Slave.parsePassiveListenerTimeout("29"));
        assertEquals(0, Slave.parsePassiveListenerTimeout("3601"));
        assertEquals(0, Slave.parsePassiveListenerTimeout("-5"));
        assertEquals(0, Slave.parsePassiveListenerTimeout("abc"));
        assertEquals(0, Slave.parsePassiveListenerTimeout("1.5"));
        assertEquals(0, Slave.parsePassiveListenerTimeout("99999999999"));
    }
}
