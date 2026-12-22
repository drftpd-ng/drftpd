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
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class SSLGetContextTest {

    private static Properties props(String... keyValues) {
        Properties p = new Properties();
        for (int i = 0; i < keyValues.length; i += 2) {
            p.setProperty(keyValues[i], keyValues[i + 1]);
        }
        return p;
    }

    /** Same kind of keystore genkey.sh creates: PKCS12, EC secp384r1, key password == store password. */
    private static Path generateKeystore(Path dir, String name, String password) throws Exception {
        Path ks = dir.resolve(name);
        String keytool = System.getProperty("java.home") + File.separator + "bin" + File.separator + "keytool";
        Process proc = new ProcessBuilder(keytool, "-genkeypair", "-keyalg", "EC", "-groupname", "secp384r1",
                "-alias", "drftpd", "-dname", "CN=drftpd", "-keypass", password, "-keystore", ks.toString(),
                "-storetype", "pkcs12", "-storepass", password, "-validity", "2")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "keytool timed out");
        assertEquals(0, proc.exitValue(), "keytool failed");
        return ks;
    }

    @Test
    public void testDefaultsWhenKeysMissing() {
        // Characterization: the old code hard-coded exactly these two values
        assertEquals("config/drftpd.key", SSLGetContext.getKeystorePath(new Properties()));
        assertEquals("drftpd", SSLGetContext.getKeystorePassword(new Properties()));
        assertEquals("config/drftpd.key", SSLGetContext.getKeystorePath(null));
        assertEquals("drftpd", SSLGetContext.getKeystorePassword(null));
        // an empty path is treated as not set
        assertEquals("config/drftpd.key", SSLGetContext.getKeystorePath(props("ssl.keystore.path", "  ")));
    }

    @Test
    public void testKeyNames() {
        assertEquals("ssl.keystore.path", SSLGetContext.KEYSTORE_PATH_KEY);
        assertEquals("ssl.keystore.password", SSLGetContext.KEYSTORE_PASSWORD_KEY);
        assertEquals("/x/y.key", SSLGetContext.getKeystorePath(props("ssl.keystore.path", " /x/y.key ")));
        assertEquals("s3cret", SSLGetContext.getKeystorePassword(props("ssl.keystore.password", "s3cret")));
    }

    @Test
    public void testOldDefaultPasswordStillWorksWithCustomPath(@TempDir Path dir) throws Exception {
        // A keystore made by the old genkey (password drftpd) loads when only the path is configured
        Path ks = generateKeystore(dir, "old.key", "drftpd");
        SSLContext ctx = SSLGetContext.createSSLContext(props("ssl.keystore.path", ks.toString()));
        assertNotNull(ctx);
        assertEquals("TLSv1.3", ctx.getProtocol());
    }

    @Test
    public void testCustomPathAndPassword(@TempDir Path dir) throws Exception {
        Path ks = generateKeystore(dir, "custom.key", "Xk9mQ2vL7pRtW4nZbC8dHs3F");
        SSLContext ctx = SSLGetContext.createSSLContext(props(
                "ssl.keystore.path", ks.toString(),
                "ssl.keystore.password", "Xk9mQ2vL7pRtW4nZbC8dHs3F"));
        assertNotNull(ctx);
        assertEquals("TLSv1.3", ctx.getProtocol());
    }

    @Test
    public void testWrongPasswordNamesTheKey(@TempDir Path dir) throws Exception {
        Path ks = generateKeystore(dir, "custom.key", "Xk9mQ2vL7pRtW4nZbC8dHs3F");
        // password missing => default "drftpd", which is wrong for this keystore: no silent other attempt
        IOException e = assertThrows(IOException.class,
                () -> SSLGetContext.createSSLContext(props("ssl.keystore.path", ks.toString())));
        assertTrue(e.getMessage().contains("ssl.keystore.password"), e.getMessage());
        assertTrue(e.getMessage().contains(ks.toString()), e.getMessage());

        IOException e2 = assertThrows(IOException.class, () -> SSLGetContext.createSSLContext(props(
                "ssl.keystore.path", ks.toString(), "ssl.keystore.password", "wrong-password-value")));
        assertTrue(e2.getMessage().contains("ssl.keystore.password"), e2.getMessage());
        // the configured password must never end up in the message
        assertFalse(e2.getMessage().contains("wrong-password-value"), e2.getMessage());
    }

    @Test
    public void testEmptyPasswordIsAnError(@TempDir Path dir) throws Exception {
        Path ks = generateKeystore(dir, "c.key", "drftpd");
        IOException e = assertThrows(IOException.class, () -> SSLGetContext.createSSLContext(
                props("ssl.keystore.path", ks.toString(), "ssl.keystore.password", "")));
        assertTrue(e.getMessage().contains("ssl.keystore.password"), e.getMessage());
        assertTrue(e.getMessage().contains("empty"), e.getMessage());
    }

    @Test
    public void testNoKeysUsesConfigDrftpdKeyRelativeToWorkingDirectory(@TempDir Path dir) throws Exception {
        // Characterization: with nothing configured the old code read config/drftpd.key with password drftpd
        Files.createDirectories(dir.resolve("config"));
        generateKeystore(dir.resolve("config"), "drftpd.key", "drftpd");
        SSLContext ctx = SSLGetContext.createSSLContext(new Properties(), dir);
        assertNotNull(ctx);
        assertEquals("TLSv1.3", ctx.getProtocol());
        // and nothing else is tried when the default file is not there
        Path empty = Files.createDirectory(dir.resolve("empty"));
        IOException e = assertThrows(IOException.class, () -> SSLGetContext.createSSLContext(new Properties(), empty));
        assertTrue(e.getMessage().contains("config/drftpd.key"), e.getMessage());
    }

    @Test
    public void testMissingKeystoreIsAnIOException(@TempDir Path dir) {
        // Characterization: the old code threw an IOException (FileNotFoundException) for a missing file
        Path missing = dir.resolve("nope.key");
        IOException e = assertThrows(IOException.class, () -> SSLGetContext.createSSLContext(
                props("ssl.keystore.path", missing.toString())));
        assertTrue(e.getMessage().contains("ssl.keystore.path"), e.getMessage());
    }

    @Test
    public void testFailureIsNotCached(@TempDir Path dir) throws Exception {
        SSLGetContext._context = null;
        try {
            Path ks = generateKeystore(dir, "c.key", "pw-one-two-three");
            Properties bad = props("ssl.keystore.path", ks.toString());
            assertThrows(GeneralSecurityException.class, () -> {
                try {
                    SSLGetContext.getSSLContext(bad);
                } catch (IOException e) {
                    throw new GeneralSecurityException(e);
                }
            });
            SSLContext ctx = SSLGetContext.getSSLContext(props("ssl.keystore.path", ks.toString(),
                    "ssl.keystore.password", "pw-one-two-three"));
            assertNotNull(ctx);
        } finally {
            SSLGetContext._context = null;
        }
    }
}
