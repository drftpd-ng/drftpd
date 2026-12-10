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

import static org.drftpd.master.sitebot.config.ServerConfig.decideTlsTrust;
import static org.junit.jupiter.api.Assertions.*;

/**
 * server.N.ssl.verify and server.N.ssl.fingerprint: parsing, the trust decision and the startup warnings.
 */
public class SiteBotConfigTlsVerifyTest {

    private static Properties tls() {
        Properties p = new Properties();
        p.setProperty("server.1.host", "irc.example.org");
        p.setProperty("server.1.port", "6697");
        p.setProperty("server.1.use_ssl", "true");
        return p;
    }

    private static SiteBotConfig config(Properties p) {
        return new SiteBotConfig(p);
    }

    @Test
    public void verifiedByDefault() {
        SiteBotConfig cfg = config(tls());
        ServerConfig sc = cfg.getServer();
        assertNull(sc.getVerify());
        assertEquals(TlsTrust.VERIFIED, sc.getTlsTrust());
        assertTrue(sc.isTlsVerificationRequired());
        assertEquals("server.1 (irc.example.org:6697)", sc.describe());
        assertTrue(cfg.getTlsWarnings().isEmpty(), cfg.getTlsWarnings().toString());
    }

    @Test
    public void verifyTrueAndFalse() {
        Properties p = tls();
        p.setProperty("server.1.ssl.verify", " TRUE ");
        assertEquals(TlsTrust.VERIFIED, config(p).getServer().getTlsTrust());
        p.setProperty("server.1.ssl.verify", "False ");
        ServerConfig sc = config(p).getServer();
        assertEquals(Boolean.FALSE, sc.getVerify());
        assertEquals(TlsTrust.UNVERIFIED, sc.getTlsTrust());
        assertFalse(sc.isTlsVerificationRequired());
    }

    @Test
    public void invalidValueKeepsVerificationOn() {
        // fail closed: a typo never turns verification off
        for (String value : new String[]{"no", "0", "off", "fasle", "yes"}) {
            Properties p = tls();
            p.setProperty("server.1.ssl.verify", value);
            ServerConfig sc = config(p).getServer();
            assertEquals(Boolean.TRUE, sc.getVerify(), value);
            assertEquals(TlsTrust.VERIFIED, sc.getTlsTrust(), value);
        }
        Properties p = tls();
        p.setProperty("server.1.ssl.verify", " ");
        assertNull(config(p).getServer().getVerify());
        assertEquals(TlsTrust.VERIFIED, config(p).getServer().getTlsTrust());
    }

    @Test
    public void verifyIsPerServer() {
        Properties p = tls();
        p.setProperty("server.1.ssl.verify", "false");
        p.setProperty("server.2.host", "irc2.example.org");
        p.setProperty("server.2.port", "6697");
        SiteBotConfig cfg = config(p);
        assertEquals(TlsTrust.UNVERIFIED, cfg.getServer().getTlsTrust());
        ServerConfig second = cfg.getServer();
        assertEquals(2, second.getIndex());
        assertEquals(TlsTrust.VERIFIED, second.getTlsTrust());
    }

    @Test
    public void noTlsNoVerification() {
        Properties p = tls();
        p.setProperty("server.1.use_ssl", "false");
        ServerConfig sc = config(p).getServer();
        assertEquals(TlsTrust.PLAIN, sc.getTlsTrust());
        assertNull(sc.getSocketFactory());
    }

    @Test
    public void fingerprintPins() {
        Properties p = tls();
        p.setProperty("server.1.ssl.verify", "false");
        p.setProperty("server.1.ssl.fingerprint", " SHA256:" + "AB:".repeat(31) + "AB ");
        ServerConfig sc = config(p).getServer();
        assertTrue(sc.isPinned());
        assertEquals(TlsTrust.PINNED, sc.getTlsTrust());
        assertEquals("SHA256:" + "AB".repeat(32), PinnedCertificateTrustManager.canonical(sc.getFingerprint()));
        assertNull(PinnedCertificateTrustManager.canonical("SHA256:1234"));
    }

    @Test
    public void decision() {
        // no TLS
        assertEquals(TlsTrust.PLAIN, decideTlsTrust(false, null, false, false, false));
        assertEquals(TlsTrust.PLAIN, decideTlsTrust(false, true, true, false, true));
        // without SASL: verified unless ssl.verify=false
        assertEquals(TlsTrust.VERIFIED, decideTlsTrust(true, null, false, false, false));
        assertEquals(TlsTrust.VERIFIED, decideTlsTrust(true, true, false, false, false));
        assertEquals(TlsTrust.UNVERIFIED, decideTlsTrust(true, false, false, false, false));
        // sasl.allow_insecure_tls only matters with SASL
        assertEquals(TlsTrust.VERIFIED, decideTlsTrust(true, null, false, true, false));
        // with SASL: ssl.verify=false alone does not turn verification off
        assertEquals(TlsTrust.VERIFIED, decideTlsTrust(true, null, true, false, false));
        assertEquals(TlsTrust.VERIFIED, decideTlsTrust(true, false, true, false, false));
        // sasl.allow_insecure_tls=true is the SASL opt-out, unless ssl.verify=true contradicts it
        assertEquals(TlsTrust.UNVERIFIED, decideTlsTrust(true, null, true, true, false));
        assertEquals(TlsTrust.UNVERIFIED, decideTlsTrust(true, false, true, true, false));
        assertEquals(TlsTrust.VERIFIED, decideTlsTrust(true, true, true, true, false));
        // a pin replaces chain and host name checks
        assertEquals(TlsTrust.PINNED, decideTlsTrust(true, false, false, false, true));
        assertEquals(TlsTrust.PINNED, decideTlsTrust(true, null, true, true, true));
    }

    @Test
    public void warningForUnverifiedServerWithoutSecrets() {
        Properties p = tls();
        p.setProperty("server.1.ssl.verify", "false");
        List<String> warnings = config(p).getTlsWarnings();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("server.1 (irc.example.org:6697)"), warnings.get(0));
        assertTrue(warnings.get(0).contains("server.1.ssl.verify=false"), warnings.get(0));
    }

    @Test
    public void warningListsTheSecretsSentOverAnUnverifiedServer() {
        Properties p = tls();
        p.setProperty("server.1.ssl.verify", "false");
        p.setProperty("server.1.password", "serverpw");
        p.setProperty("services.nickserv.enable", "true");
        p.setProperty("services.nickserv.register.password", "nspw");
        p.setProperty("channel.1", "#chan");
        p.setProperty("channel.1.chankey", "key");
        p.setProperty("channel.1.perms", "*");
        List<String> warnings = config(p).getTlsWarnings();
        assertEquals(2, warnings.size(), warnings.toString());
        String secrets = warnings.get(1);
        assertTrue(secrets.contains("server.1.password"), secrets);
        assertTrue(secrets.contains("NickServ"), secrets);
        assertTrue(secrets.contains("channel keys"), secrets);
        assertTrue(secrets.contains("server.1 (irc.example.org:6697)"), secrets);
        // never the secrets themselves
        for (String w : warnings) {
            assertFalse(w.contains("serverpw") || w.contains("nspw") || w.contains("=key"), w);
        }
    }

    @Test
    public void saslInsecureTlsWarnsAboutTheSaslPassword() {
        Properties p = tls();
        p.setProperty("server.1.sasl.username", "bot");
        p.setProperty("server.1.sasl.password", "saslpw");
        p.setProperty("server.1.sasl.allow_insecure_tls", "true");
        List<String> warnings = config(p).getTlsWarnings();
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("sasl.allow_insecure_tls=true"), warnings.get(0));
        assertTrue(warnings.get(1).contains("SASL password"), warnings.get(1));
    }

    @Test
    public void noSecretsWarningForVerifiedOrNickservDisabled() {
        Properties p = tls();
        p.setProperty("server.1.password", "serverpw");
        p.setProperty("services.nickserv.enable", "true");
        p.setProperty("services.nickserv.register.password", "nspw");
        assertTrue(config(p).getTlsWarnings().isEmpty());
        p.setProperty("server.1.ssl.verify", "false");
        p.setProperty("server.1.password", "");
        p.setProperty("services.nickserv.enable", "false");
        assertEquals(1, config(p).getTlsWarnings().size());
    }

    @Test
    public void plaintextServerWarnsAboutTheSecretsSentInClear() {
        Properties p = tls();
        p.setProperty("server.1.use_ssl", "false");
        p.setProperty("server.1.password", "serverpw");
        p.setProperty("services.nickserv.enable", "true");
        p.setProperty("services.nickserv.register.password", "nspw");
        p.setProperty("channel.1", "#chan");
        p.setProperty("channel.1.chankey", "key");
        p.setProperty("channel.1.perms", "*");
        List<String> warnings = config(p).getTlsWarnings();
        assertEquals(1, warnings.size(), warnings.toString());
        String w = warnings.get(0);
        assertTrue(w.contains("server.1 (irc.example.org:6697)"), w);
        assertTrue(w.contains("clear text") && w.contains("server.1.use_ssl=false"), w);
        assertTrue(w.contains("server.1.password") && w.contains("NickServ") && w.contains("channel keys"), w);
        assertFalse(w.contains("SASL"), w);
        assertFalse(w.contains("serverpw") || w.contains("nspw"), w);
    }

    @Test
    public void plaintextSaslOnlyListedWhenItIsSent() {
        Properties p = tls();
        p.setProperty("server.1.use_ssl", "false");
        p.setProperty("server.1.sasl.username", "bot");
        p.setProperty("server.1.sasl.password", "saslpw");
        // refused without TLS (sasl.allow_plaintext=false): nothing is sent, no warning
        assertTrue(config(p).getTlsWarnings().isEmpty(), config(p).getTlsWarnings().toString());
        p.setProperty("server.1.sasl.allow_plaintext", "true");
        List<String> warnings = config(p).getTlsWarnings();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("SASL password") && warnings.get(0).contains("clear text"), warnings.get(0));
    }

    @Test
    public void plaintextServerWithoutSecretsHasNoWarning() {
        Properties p = tls();
        p.setProperty("server.1.use_ssl", "false");
        p.setProperty("server.1.password", "");
        assertTrue(config(p).getTlsWarnings().isEmpty());
    }

    @Test
    public void distConfigPassesVerificationOutOfTheBox() throws Exception {
        Properties p = new Properties();
        try (java.io.InputStream in = getClass().getClassLoader()
                .getResourceAsStream("master/config/plugins/irc.conf.dist")) {
            assertNotNull(in, "irc.conf.dist not on the test classpath");
            p.load(in);
        }
        SiteBotConfig cfg = config(p);
        ServerConfig sc = cfg.getServer();
        assertEquals(TlsTrust.VERIFIED, sc.getTlsTrust());
        // a host name, not an IP address that can never match a certificate name
        assertFalse(sc.getHostName().matches("[0-9.:]+"), sc.getHostName());
        assertNull(p.getProperty("server.1.ssl.verify"));
        assertNull(p.getProperty("server.1.ssl.fingerprint"));
        assertTrue(cfg.getTlsWarnings().isEmpty(), cfg.getTlsWarnings().toString());
    }

    @Test
    public void verifyFalseWithFingerprintWarnsThatThePinWins() {
        Properties p = tls();
        p.setProperty("server.1.ssl.verify", "false");
        p.setProperty("server.1.ssl.fingerprint", "SHA256:" + "AB".repeat(32));
        p.setProperty("server.1.password", "serverpw");
        SiteBotConfig cfg = config(p);
        assertEquals(TlsTrust.PINNED, cfg.getServer().getTlsTrust());
        List<String> warnings = cfg.getTlsWarnings();
        // one warning, and no "not verified" or secrets warning since the pinned connection is checked
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("server.1.ssl.verify=false is ignored")
                && warnings.get(0).contains("ssl.fingerprint"), warnings.get(0));
        p.remove("server.1.ssl.verify");
        assertTrue(config(p).getTlsWarnings().isEmpty());
    }

    @Test
    public void ignoredOptOutsAreReported() {
        Properties p = tls();
        p.setProperty("server.1.sasl.username", "bot");
        p.setProperty("server.1.sasl.password", "saslpw");
        p.setProperty("server.1.ssl.verify", "false");
        List<String> warnings = config(p).getTlsWarnings();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("server.1.ssl.verify=false is ignored"), warnings.get(0));

        p.setProperty("server.1.ssl.verify", "true");
        p.setProperty("server.1.sasl.allow_insecure_tls", "true");
        warnings = config(p).getTlsWarnings();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("sasl.allow_insecure_tls=true is ignored"), warnings.get(0));
    }

    @Test
    public void failureHintNamesTheKeys() {
        Properties p = tls();
        ServerConfig sc = config(p).getServer();
        String hint = SiteBot.tlsFailureHint(sc, TlsTrust.VERIFIED);
        assertTrue(hint.contains("server.1.ssl.verify=false"), hint);
        assertTrue(hint.contains("server.1.ssl.fingerprint"), hint);
        assertTrue(hint.contains("irc.example.org"), hint);
        assertTrue(SiteBot.tlsFailureHint(sc, TlsTrust.PINNED).contains("server.1.ssl.fingerprint"));
        assertNull(SiteBot.tlsFailureHint(sc, TlsTrust.UNVERIFIED));
    }
}
