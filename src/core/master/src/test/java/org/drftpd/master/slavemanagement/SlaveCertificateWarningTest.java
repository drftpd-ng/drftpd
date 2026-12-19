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
package org.drftpd.master.slavemanagement;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class SlaveCertificateWarningTest {

    private static final String PIN = "SHA256:" + "AB".repeat(32);

    @Test
    public void verificationNoneAndNoPinWarns() {
        SlaveCertificateWarning w = new SlaveCertificateWarning(true);
        assertTrue(w.shouldWarn("slave1", null));
        assertTrue(w.shouldWarn("slave2", ""));
        assertTrue(w.shouldWarn("slave3", "   "));
    }

    @Test
    public void pinPresentDoesNotWarn() {
        SlaveCertificateWarning w = new SlaveCertificateWarning(true);
        assertFalse(w.shouldWarn("slave1", PIN));
        assertFalse(w.shouldWarn("slave1", PIN));
    }

    @Test
    public void verificationEnabledDoesNotWarn() {
        SlaveCertificateWarning w = new SlaveCertificateWarning(false);
        assertFalse(w.shouldWarn("slave1", null));
        assertFalse(w.shouldWarn("slave1", PIN));
    }

    @Test
    public void warnsOncePerSlaveName() {
        SlaveCertificateWarning w = new SlaveCertificateWarning(true);
        assertTrue(w.shouldWarn("slave1", null));
        // reconnects of the same slave
        assertFalse(w.shouldWarn("slave1", null));
        assertFalse(w.shouldWarn("SLAVE1", null));
        // another slave still gets its own warning
        assertTrue(w.shouldWarn("slave2", null));
        assertFalse(w.shouldWarn("slave2", null));
    }

    @Test
    public void pinnedConnectDoesNotUseUpTheWarning() {
        // A slave that was pinned and is unpinned later still gets one warning
        SlaveCertificateWarning w = new SlaveCertificateWarning(true);
        assertFalse(w.shouldWarn("slave1", PIN));
        assertTrue(w.shouldWarn("slave1", null));
        assertFalse(w.shouldWarn("slave1", null));
    }

    @Test
    public void warnedOncePerRunNotAcrossRuns() {
        // A new master run creates a new instance: the slave is warned about again
        assertTrue(new SlaveCertificateWarning(true).shouldWarn("slave1", null));
        assertTrue(new SlaveCertificateWarning(true).shouldWarn("slave1", null));
    }

    @Test
    public void slaveConnectedWithoutCertificateRecordsTheWarning() {
        SlaveCertificateWarning w = new SlaveCertificateWarning(true);
        assertDoesNotThrow(() -> w.slaveConnected("slave1", null, null));
        assertFalse(w.shouldWarn("slave1", null));
    }

    @Test
    public void startupWarnsWhenVerificationIsNone() {
        SlaveCertificateWarning w = new SlaveCertificateWarning(true);
        assertTrue(w.shouldWarnAtStartup(0, Collections.emptyList()));
        assertTrue(w.shouldWarnAtStartup(2, List.of("slave2")));
        assertTrue(w.shouldWarnAtStartup(2, List.of("slave1", "slave2")));
    }

    @Test
    public void startupDoesNotWarnWhenAllSlavesArePinned() {
        assertFalse(new SlaveCertificateWarning(true).shouldWarnAtStartup(2, Collections.emptyList()));
    }

    @Test
    public void startupDoesNotWarnWhenVerificationIsEnabled() {
        SlaveCertificateWarning w = new SlaveCertificateWarning(false);
        assertFalse(w.shouldWarnAtStartup(0, Collections.emptyList()));
        assertFalse(w.shouldWarnAtStartup(2, List.of("slave1")));
    }

    @Test
    public void aSlaveWithTheMastersKeyWarnsOncePerSlave() {
        // whatever verification_mode and pin: a copy of the master's key is always worth a warning
        for (boolean verificationDisabled : new boolean[]{true, false}) {
            SlaveCertificateWarning w = new SlaveCertificateWarning(verificationDisabled);
            assertTrue(w.shouldWarnSameKey("slave1", true));
            assertFalse(w.shouldWarnSameKey("slave1", true));
            assertFalse(w.shouldWarnSameKey("SLAVE1", true));
            assertTrue(w.shouldWarnSameKey("slave2", true));
        }
    }

    @Test
    public void aSlaveWithItsOwnKeyDoesNotWarn() {
        SlaveCertificateWarning w = new SlaveCertificateWarning(true);
        assertFalse(w.shouldWarnSameKey("slave1", false));
        // and a later connection with the master's key still warns
        assertTrue(w.shouldWarnSameKey("slave1", true));
    }
}
