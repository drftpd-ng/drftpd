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
package org.drftpd.master.sitebot;

import org.drftpd.master.sitebot.config.ServerConfig;
import org.drftpd.master.sitebot.config.ServerConfig.TlsTrust;
import org.drftpd.master.sitebot.config.SiteBotConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * server.N.sasl.mechanism and server.N.ssl.client_cert: when SASL is used, refused, and what it means for TLS.
 */
public class SiteBotConfigSaslMechanismTest {

    private static Properties tls(String mechanism) {
        Properties p = SiteBotSaslConnectTest.baseProperties(6697, false);
        p.setProperty("server.1.use_ssl", "true");
        if (mechanism != null) {
            p.setProperty("server.1.sasl.mechanism", mechanism);
        }
        return p;
    }

    private static ServerConfig server(Properties p) {
        return new SiteBotConfig(p).getServer();
    }

    private static void assertRefused(Properties p, String reason) {
        ServerConfig sc = server(p);
        assertTrue(sc.isSaslEnabled());
        assertNotNull(sc.getSaslRefusal());
        assertTrue(sc.getSaslRefusal().contains(reason), sc.getSaslRefusal());
        assertFalse(sc.getSaslRefusal().contains("s3cret"), sc.getSaslRefusal());
    }

    @Test
    public void notSetIsPlainAsBefore() {
        for (String value : new String[]{null, "", "  "}) {
            ServerConfig sc = server(tls(value));
            assertEquals(SaslMechanism.PLAIN, sc.getSaslMechanism());
            assertTrue(sc.isSaslEnabled());
            assertNull(sc.getSaslRefusal());
            // without a name or a password SASL is off, without an error
            for (String key : new String[]{"username", "password"}) {
                Properties p = tls(value);
                p.setProperty("server.1.sasl." + key, "");
                assertFalse(server(p).isSaslEnabled());
                assertNull(server(p).getSaslRefusal());
            }
            // and the reason logged without TLS is the one of before
            Properties p = tls(value);
            p.setProperty("server.1.use_ssl", "false");
            assertEquals("use_ssl=false: refusing to send the SASL password in clear text (set use_ssl=true, or"
                    + " sasl.allow_plaintext=true to override)", server(p).getSaslRefusal());
        }
        // PLAIN has no limit on the characters
        Properties p = tls(null);
        p.setProperty("server.1.sasl.password", "caf\u00e9");
        assertNull(server(p).getSaslRefusal());
    }

    @Test
    public void explicitValues() {
        assertEquals(SaslMechanism.PLAIN, server(tls("plain")).getSaslMechanism());
        assertEquals(SaslMechanism.SCRAM_SHA_256, server(tls(" scram-sha-256 ")).getSaslMechanism());
        assertEquals(SaslMechanism.SCRAM_SHA_512, server(tls("SCRAM-SHA-512")).getSaslMechanism());
        assertEquals(SaslMechanism.EXTERNAL, server(tls("External")).getSaslMechanism());
        assertNull(server(tls("SCRAM-SHA-512")).getSaslRefusal());
    }

    @Test
    public void invalidMechanismIsRefused() {
        for (String value : new String[]{"SCRAM", "SCRAM-SHA-1", "SCRAM-SHA-256-PLUS", "PLAIN,EXTERNAL", "auto", "none"}) {
            assertRefused(tls(value), "sasl.mechanism=" + value + " is not valid");
            assertEquals(TlsTrust.VERIFIED, server(tls(value)).getTlsTrust());
        }
        // also without credentials: a typo is never silent
        Properties p = tls("EXTERN");
        p.setProperty("server.1.sasl.username", "");
        p.setProperty("server.1.sasl.password", "");
        assertRefused(p, "is not valid");
    }

    @Test
    public void explicitMechanismNeedsItsSettings() {
        for (String mechanism : new String[]{"PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512"}) {
            Properties p = tls(mechanism);
            p.setProperty("server.1.sasl.password", "");
            assertRefused(p, "needs sasl.username and sasl.password");
            p = tls(mechanism);
            p.setProperty("server.1.use_ssl", "false");
            assertRefused(p, "use_ssl=false");
            p.setProperty("server.1.sasl.allow_plaintext", "true");
            assertNull(server(p).getSaslRefusal());
        }
        Properties p = tls("SCRAM-SHA-256");
        p.setProperty("server.1.sasl.password", "caf\u00e9");
        assertRefused(p, "printable ASCII");
    }

    @Test
    public void externalNeedsTlsAndACertificateButNoPassword() {
        Properties p = tls("EXTERNAL");
        p.setProperty("server.1.sasl.username", "");
        p.setProperty("server.1.sasl.password", "");
        assertRefused(p, "ssl.client_cert");
        p.setProperty("server.1.ssl.client_cert", "bot.pem");
        assertNull(server(p).getSaslRefusal());
        assertTrue(server(p).isSaslEnabled());
        // no way around TLS
        p.setProperty("server.1.use_ssl", "false");
        p.setProperty("server.1.sasl.allow_plaintext", "true");
        assertRefused(p, "use_ssl=true");
    }

    @Test
    public void tlsIsVerifiedWithEveryMechanism() {
        for (SaslMechanism m : SaslMechanism.values()) {
            Properties p = tls(m.toString());
            p.setProperty("server.1.ssl.client_cert", "bot.pem");
            p.setProperty("server.1.ssl.verify", "false");
            assertEquals(TlsTrust.VERIFIED, server(p).getTlsTrust(), m.toString());
            p.setProperty("server.1.sasl.allow_insecure_tls", "true");
            assertEquals(TlsTrust.UNVERIFIED, server(p).getTlsTrust(), m.toString());
        }
    }

    @Test
    public void warningsNameWhatIsSent() {
        Properties p = tls("SCRAM-SHA-512");
        p.setProperty("server.1.sasl.allow_insecure_tls", "true");
        List<String> warnings = new SiteBotConfig(p).getTlsWarnings();
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(1).contains("a proof of the SASL password"), warnings.get(1));

        p = tls("EXTERNAL");
        p.setProperty("server.1.ssl.client_cert", "bot.pem");
        p.setProperty("server.1.sasl.allow_insecure_tls", "true");
        warnings = new SiteBotConfig(p).getTlsWarnings();
        assertEquals(1, warnings.size(), warnings.toString());
        assertFalse(warnings.get(0).contains("SASL password"), warnings.get(0));
    }

    @Test
    public void unusedClientCertIsReported() {
        for (String mechanism : new String[]{null, "PLAIN", "SCRAM-SHA-256"}) {
            Properties p = tls(mechanism);
            assertTrue(new SiteBotConfig(p).getTlsWarnings().isEmpty());
            p.setProperty("server.1.ssl.client_cert", "bot.pem");
            List<String> warnings = new SiteBotConfig(p).getTlsWarnings();
            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains("server.1.ssl.client_cert is ignored"), warnings.get(0));
        }
    }

    @Test
    public void forgottenMechanismIsRefusedWhenRequired() {
        Properties p = tls(null);
        p.setProperty("server.1.ssl.client_cert", "bot.pem");
        p.setProperty("server.1.sasl.required", "true");
        // complete credentials: PLAIN, as before
        assertNull(server(p).getSaslRefusal());
        for (String key : new String[]{"username", "password"}) {
            p.setProperty("server.1.sasl." + key, "");
            assertRefused(p, "ssl.client_cert is set without sasl.mechanism=EXTERNAL");
        }
        p.setProperty("server.1.sasl.required", "false");
        assertFalse(server(p).isSaslEnabled());
        assertNull(server(p).getSaslRefusal());
    }

    @Test
    public void requiredWithoutCredentialsIsReportedButStaysWithoutEffect() {
        for (String key : new String[]{"username", "password"}) {
            Properties p = tls(null);
            p.setProperty("server.1.sasl.required", "true");
            assertTrue(new SiteBotConfig(p).getTlsWarnings().isEmpty());
            p.setProperty("server.1.sasl." + key, "");
            assertFalse(server(p).isSaslEnabled());
            assertNull(server(p).getSaslRefusal());
            List<String> warnings = new SiteBotConfig(p).getTlsWarnings().stream()
                    .filter(w -> w.contains("server.1.sasl.required=true has no effect")).toList();
            assertEquals(1, warnings.size(), warnings.toString());
            assertFalse(warnings.get(0).contains("s3cret"), warnings.get(0));
            p.setProperty("server.1.sasl.required", "false");
            assertTrue(new SiteBotConfig(p).getTlsWarnings().stream().noneMatch(w -> w.contains("no effect")));
        }
    }

    @Test
    public void distConfigHasSaslOff() throws Exception {
        Properties p = new Properties();
        try (java.io.InputStream in = getClass().getClassLoader()
                .getResourceAsStream("master/config/plugins/irc.conf.dist")) {
            p.load(in);
        }
        assertEquals("", p.getProperty("server.1.sasl.mechanism"));
        ServerConfig sc = server(p);
        assertFalse(sc.isSaslEnabled());
        assertFalse(sc.hasClientCert());
        assertNull(sc.getSaslRefusal());
    }
}
