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
package org.drftpd.common.network;

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

public class SSLServiceVerificationModeTest {

    private static TlsConfiguration config(String verificationMode) {
        Properties p = new Properties();
        if (verificationMode != null) {
            p.setProperty("test.ssl.verification_mode", verificationMode);
        }
        return TlsConfiguration.load("test.ssl.", p);
    }

    @Test
    public void noneDisablesVerification() {
        assertTrue(SSLService.isCertificateVerificationDisabled(config("none")));
    }

    @Test
    public void certificateAndFullVerify() {
        assertFalse(SSLService.isCertificateVerificationDisabled(config("certificate")));
        assertFalse(SSLService.isCertificateVerificationDisabled(config("full")));
    }

    @Test
    public void missingSettingUsesTheDefault() {
        // The default is full verification; the shipped .conf.dist files set none explicitly
        assertFalse(SSLService.isCertificateVerificationDisabled(config(null)));
    }
}
