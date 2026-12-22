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

import org.elasticsearch.common.ssl.SslConfiguration;
import org.elasticsearch.common.ssl.SslConfigurationLoader;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

public class SSLServiceVerificationModeTest {

    /** Reads settings from Properties, like the master and slave loaders do. */
    private static class Loader extends SslConfigurationLoader {
        private final Properties _props;

        Loader(Properties props) {
            super("test.ssl.");
            _props = props;
        }

        @Override
        protected String getSettingAsString(String key) {
            return _props.getProperty(key);
        }

        @Override
        protected char[] getSecureSetting(String key) {
            return null;
        }

        @Override
        protected List<String> getSettingAsList(String key) {
            return null;
        }
    }

    private static SslConfiguration config(String verificationMode) {
        Properties p = new Properties();
        if (verificationMode != null) {
            p.setProperty("test.ssl.verification_mode", verificationMode);
        }
        return new Loader(p).load(Paths.get(""));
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
    public void missingSettingUsesTheLibraryDefault() {
        // The elasticsearch default is full verification; the shipped .conf.dist files set none explicitly
        assertFalse(SSLService.isCertificateVerificationDisabled(config(null)));
    }
}
