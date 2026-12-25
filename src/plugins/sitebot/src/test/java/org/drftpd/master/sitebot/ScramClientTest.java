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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.security.sasl.SaslException;

import static org.junit.jupiter.api.Assertions.*;

public class ScramClientTest {

    private static final String NONCE = "rOprNGfwEbeRWgbNEkqO";
    private static final String SALT = "W22ZaJ0SNY7soEsUEjb6gQ==";
    private static final String SIGNATURE = "v=6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=";

    private static ScramClient client() {
        return new ScramClient(SaslMechanism.SCRAM_SHA_256, "user", "pencil", NONCE);
    }

    private static String challenge(String iterations) {
        return "r=" + NONCE + "%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,s=" + SALT + ",i=" + iterations;
    }

    /** The example of RFC 7677, section 3. */
    @Test
    public void rfc7677Vector() throws Exception {
        ScramClient c = client();
        assertEquals("n,,n=user,r=" + NONCE, c.clientFirst());
        assertEquals("c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,"
                + "p=dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=", c.clientFinal(challenge("4096")));
        c.verifyServerFinal(SIGNATURE);
    }

    /**
     * Computed with hashlib and hmac of Python. The name ("bot,=x") and the password contain the two characters that
     * are escaped in a name.
     */
    @Test
    public void sha512Vector() throws Exception {
        ScramClient c = new ScramClient(SaslMechanism.SCRAM_SHA_512, "bot,=x", "p,=w d", "fyko+d2lbbFgONRv9qkxdawL");
        assertEquals("n,,n=bot=2C=3Dx,r=fyko+d2lbbFgONRv9qkxdawL", c.clientFirst());
        assertEquals("c=biws,r=fyko+d2lbbFgONRv9qkxdawL3rfcNHYJY1ZVvWVs7j,p=ge01uKQn0O+7r4+PxOGQtfVdYDUviggvzWNXyUDD"
                        + "Cb3YW5AXIq2CsEgVGoFTCWw7V39jJEHBAsbnzAG7DbYCvg==",
                c.clientFinal("r=fyko+d2lbbFgONRv9qkxdawL3rfcNHYJY1ZVvWVs7j,s=ZHJmdHBkLXRlc3Qtc2FsdA==,i=10000"));
        c.verifyServerFinal("v=fo21gdyCW14WWHUjOjCmggb/XZEw/7aulFI3kiHtlmtkvBu9duXH1ilMbkTZm6B4yo6cnlOJkIIX6IDx1m3Lyg==");
    }

    @Test
    public void everyLoginHasItsOwnNonce() {
        String first = new ScramClient(SaslMechanism.SCRAM_SHA_256, "user", "pencil").clientFirst();
        String second = new ScramClient(SaslMechanism.SCRAM_SHA_256, "user", "pencil").clientFirst();
        assertNotEquals(first, second);
        assertTrue(first.matches("n,,n=user,r=[A-Za-z0-9+/]{32}"), first);
    }

    @Test
    @Timeout(20)
    public void iterationsOutOfBounds() {
        for (String i : new String[]{"0", "-4096", "1", "4095", "1000001", "2147483647", "4294971392",
                "99999999999999999999", "", "+4096", "04096", " 4096", "4096x"}) {
            SaslException e = assertThrows(SaslException.class, () -> client().clientFinal(challenge(i)), i);
            assertTrue(e.getMessage().contains("iteration count"), e.getMessage());
        }
    }

    @Test
    @Timeout(20)
    public void highestIterationCountIsUsable() {
        // must end long before the 30 seconds of the negotiation
        assertDoesNotThrow(() -> client().clientFinal(challenge("1000000")));
    }

    @Test
    public void badChallenges() {
        for (String s : new String[]{
                "", "r=", "x", "e=other-error",
                // nonce: another one, only ours, with a space
                "r=other,s=" + SALT + ",i=4096", "r=" + NONCE + ",s=" + SALT + ",i=4096",
                "r=" + NONCE + "a b,s=" + SALT + ",i=4096",
                // salt: empty, not base64, without its padding
                "r=" + NONCE + "x,s=,i=4096", "r=" + NONCE + "x,s=!!!!,i=4096",
                "r=" + NONCE + "x,s=W22ZaJ0SNY7soEsUEjb6gQ,i=4096",
                // order, missing field, mandatory extension
                "s=" + SALT + ",r=" + NONCE + "x,i=4096", "r=" + NONCE + "x,s=" + SALT,
                "m=ext,r=" + NONCE + "x,s=" + SALT + ",i=4096"}) {
            assertThrows(SaslException.class, () -> client().clientFinal(s), s);
        }
    }

    @Test
    public void badSignatures() throws Exception {
        ScramClient c = client();
        // before the challenge there is nothing to compare with
        assertThrows(SaslException.class, () -> c.verifyServerFinal(SIGNATURE));
        c.clientFinal(challenge("4096"));
        for (String s : new String[]{"", "v=", "v=AAAA", "v=!", SIGNATURE.replace("v=6", "v=7"), "V" + SIGNATURE.substring(1),
                SIGNATURE.substring(0, SIGNATURE.length() - 1)}) {
            assertThrows(SaslException.class, () -> c.verifyServerFinal(s), s);
        }
        SaslException e = assertThrows(SaslException.class, () -> c.verifyServerFinal("e=invalid-proof"));
        assertTrue(e.getMessage().contains("invalid-proof"), e.getMessage());
        // no line breaks of the server in the log
        e = assertThrows(SaslException.class, () -> c.verifyServerFinal("e=a\r\nb"));
        assertFalse(e.getMessage().contains("\n"), e.getMessage());
        c.verifyServerFinal(SIGNATURE + ",x=extension");
    }

    @Test
    public void onlyPrintableAscii() {
        assertTrue(ScramClient.isSupportedText("a B~!,="));
        for (String s : new String[]{"caf\u00e9", "a\u00a0b", "tab\t", "\u007f"}) {
            assertFalse(ScramClient.isSupportedText(s), s);
            assertThrows(IllegalArgumentException.class,
                    () -> new ScramClient(SaslMechanism.SCRAM_SHA_256, "user", s, NONCE));
        }
    }
}
