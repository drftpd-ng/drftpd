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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SCRAM and EXTERNAL in {@link SaslNegotiator}, mostly against servers that do not play by the rules.
 */
public class SaslNegotiatorMechanismTest {

    private static final String SUCCESS = ":irc.example.net 903 drftpd :SASL authentication successful";

    private final List<String> sent = new ArrayList<>();

    private SaslNegotiator start(SaslMechanism mechanism, boolean required) {
        sent.clear();
        SaslNegotiator n = new SaslNegotiator(mechanism, "drftpd",
                mechanism == SaslMechanism.EXTERNAL ? null : "s3cret", required, 30000L);
        sent.addAll(n.start(0L));
        return n;
    }

    /** Up to the first message of the mechanism. */
    private SaslNegotiator begin(SaslMechanism mechanism, boolean required) {
        SaslNegotiator n = start(mechanism, required);
        feed(n, ":irc.example.net CAP * LS :sasl=EXTERNAL,PLAIN,SCRAM-SHA-256,SCRAM-SHA-512");
        feed(n, ":irc.example.net CAP * ACK :sasl");
        assertEquals("AUTHENTICATE " + mechanism, last());
        feed(n, "AUTHENTICATE +");
        return n;
    }

    private void feed(SaslNegotiator n, String line) {
        SaslNegotiator.Result r = n.handleLine(line, 1L);
        assertTrue(r.isConsumed(), line);
        sent.addAll(r.getLinesToSend());
    }

    private void feedMessage(SaslNegotiator n, String message) {
        for (String line : SaslNegotiator.buildPayload(message.getBytes(StandardCharsets.UTF_8))) {
            feed(n, line);
        }
    }

    private String last() {
        return sent.get(sent.size() - 1);
    }

    private String lastMessage() {
        return new String(Base64.getDecoder().decode(last().substring("AUTHENTICATE ".length())), StandardCharsets.UTF_8);
    }

    private void assertFailed(SaslNegotiator n) {
        assertFalse(n.isAuthenticated());
        assertFalse(n.isPending());
        assertFalse(n.isAborted());
        assertEquals(List.of("AUTHENTICATE *", "CAP END"), sent.subList(sent.size() - 2, sent.size()));
        // whatever the server says now, it stays a failure
        int count = sent.size();
        n.handleLine(SUCCESS, 1L);
        feed(n, "AUTHENTICATE abcd");
        assertFalse(n.isAuthenticated());
        assertEquals(count, sent.size());
        assertFalse(sent.contains("AUTHENTICATE PLAIN"));
    }

    @Test
    public void scramSuccess() throws Exception {
        for (SaslMechanism m : new SaslMechanism[]{SaslMechanism.SCRAM_SHA_256, SaslMechanism.SCRAM_SHA_512}) {
            ScramTestServer server = new ScramTestServer(m.getHash(), "s3cret");
            SaslNegotiator n = begin(m, true);
            feedMessage(n, server.serverFirst(lastMessage()));
            feedMessage(n, server.serverFinal(lastMessage()));
            assertEquals("AUTHENTICATE +", last());
            assertTrue(n.isPending());
            feed(n, SUCCESS);
            assertEquals("CAP END", last());
            assertTrue(n.isAuthenticated());
            for (String line : sent) {
                assertFalse(line.contains("s3cret"), line);
            }
        }
    }

    @Test
    public void scramWrongPassword() throws Exception {
        ScramTestServer server = new ScramTestServer("SHA-512", "another");
        SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_512, false);
        feedMessage(n, server.serverFirst(lastMessage()));
        feedMessage(n, server.serverFinal(lastMessage()));
        assertFailed(n);
        assertTrue(n.getFailureReason().contains("invalid-proof"), n.getFailureReason());
    }

    @Test
    public void scramServerWithoutThePassword() throws Exception {
        SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_256, false);
        feedMessage(n, new ScramTestServer("SHA-256", "s3cret").serverFirst(lastMessage()));
        feedMessage(n, "v=" + Base64.getEncoder().encodeToString(new byte[32]));
        assertFailed(n);
        assertTrue(n.getFailureReason().contains("signature"), n.getFailureReason());
    }

    @Test
    public void scramSuccessBeforeTheSignature() throws Exception {
        for (String success : new String[]{SUCCESS, ":irc.example.net 907 drftpd :already"}) {
            // instead of the challenge
            SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_256, false);
            feed(n, success);
            assertFailed(n);
            // instead of the signature
            n = begin(SaslMechanism.SCRAM_SHA_256, false);
            feedMessage(n, new ScramTestServer("SHA-256", "s3cret").serverFirst(lastMessage()));
            feed(n, success);
            assertFailed(n);
            // before anything was asked
            n = start(SaslMechanism.SCRAM_SHA_256, false);
            feed(n, success);
            assertFailed(n);
            // and required
            n = begin(SaslMechanism.SCRAM_SHA_256, true);
            feed(n, success);
            assertTrue(n.isAborted());
            assertFalse(sent.contains("CAP END"));
        }
    }

    @Test
    public void scramBadChallenges() {
        for (String line : new String[]{"AUTHENTICATE +", "AUTHENTICATE", "AUTHENTICATE !!!", "AUTHENTICATE abc",
                "AUTHENTICATE cj1ub25jZQ", "AUTHENTICATE " + "a".repeat(401)}) {
            SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_256, false);
            feed(n, line);
            assertFailed(n);
        }
        SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_256, false);
        feedMessage(n, "r=another-nonce,s=c2FsdA==,i=4096");
        assertFailed(n);
        n = begin(SaslMechanism.SCRAM_SHA_256, true);
        feedMessage(n, "r=another-nonce,s=c2FsdA==,i=4096");
        assertTrue(n.isAborted());
    }

    @Test
    public void scramEndlessChunks() {
        SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_512, false);
        String chunk = "AUTHENTICATE " + "A".repeat(400);
        int chunks = 0;
        while (n.isPending() && chunks < 100) {
            feed(n, chunk);
            chunks++;
        }
        assertEquals(SaslNegotiator.MAX_CHALLENGE_LENGTH / 400 + 1, chunks);
        assertFailed(n);
    }

    @Test
    public void scramChunksBothWays() throws Exception {
        // a challenge of exactly 400 characters ends with "AUTHENTICATE +"
        SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_256, false);
        String first = "r=" + lastMessage().substring(lastMessage().indexOf(",r=") + 3) + "x,s=c2FsdA==,i=4096,x=";
        List<String> lines = SaslNegotiator.buildPayload((first + "y".repeat(300 - first.length()))
                .getBytes(StandardCharsets.UTF_8));
        assertEquals(2, lines.size());
        int count = sent.size();
        feed(n, lines.get(0));
        assertEquals(count, sent.size());
        feed(n, lines.get(1));
        assertTrue(lastMessage().startsWith("c=biws,r="), lastMessage());

        // a long name is sent in chunks
        SaslNegotiator longName = new SaslNegotiator(SaslMechanism.SCRAM_SHA_256, "n".repeat(400), "s3cret", false, 30000L);
        sent.addAll(longName.start(0L));
        feed(longName, ":irc.example.net CAP * LS :sasl");
        feed(longName, ":irc.example.net CAP * ACK :sasl");
        feed(longName, "AUTHENTICATE +");
        assertEquals("AUTHENTICATE ".length() + 400, sent.get(sent.size() - 2).length());
    }

    @Test
    public void scramTimeoutWhileWaiting() throws Exception {
        SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_256, false);
        assertEquals(List.of("CAP END"), n.checkTimeout(30000L));
        n = begin(SaslMechanism.SCRAM_SHA_256, true);
        feedMessage(n, new ScramTestServer("SHA-256", "s3cret").serverFirst(lastMessage()));
        assertTrue(n.checkTimeout(30000L).isEmpty());
        assertTrue(n.isAborted());
    }

    @Test
    public void notOfferedIsNeverReplaced() {
        // the list of Libera.Chat: no SCRAM-SHA-256
        String ls = ":irc.example.net CAP * LS :sasl=ECDSA-NIST256P-CHALLENGE,EXTERNAL,PLAIN,SCRAM-SHA-512";
        SaslNegotiator n = start(SaslMechanism.SCRAM_SHA_256, false);
        feed(n, ls);
        assertEquals(List.of("CAP LS 302", "CAP END"), sent);
        assertTrue(n.getFailureReason().contains("does not offer SASL SCRAM-SHA-256"), n.getFailureReason());
        n = start(SaslMechanism.SCRAM_SHA_256, true);
        feed(n, ls);
        assertEquals(List.of("CAP LS 302"), sent);
        assertTrue(n.isAborted());
        start(SaslMechanism.SCRAM_SHA_512, true);
        n = start(SaslMechanism.SCRAM_SHA_512, true);
        feed(n, ls);
        assertEquals("CAP REQ :sasl", last());
    }

    @Test
    public void externalWithAndWithoutName() {
        SaslNegotiator n = begin(SaslMechanism.EXTERNAL, false);
        assertEquals("drftpd", lastMessage());
        feed(n, SUCCESS);
        assertTrue(n.isAuthenticated());
        assertEquals("CAP END", last());

        for (String name : new String[]{null, ""}) {
            sent.clear();
            n = new SaslNegotiator(SaslMechanism.EXTERNAL, name, null, false, 30000L);
            sent.addAll(n.start(0L));
            feed(n, ":irc.example.net CAP * LS :sasl");
            feed(n, ":irc.example.net CAP * ACK :sasl");
            feed(n, "AUTHENTICATE +");
            assertEquals(List.of("CAP LS 302", "CAP REQ :sasl", "AUTHENTICATE EXTERNAL", "AUTHENTICATE +"), sent);
            feed(n, ":irc.example.net 904 drftpd :SASL authentication failed");
            assertEquals("CAP END", last());
        }
    }

    @Test
    public void lostConnectionIsAFailureRequiredOrNot() {
        for (SaslMechanism mechanism : SaslMechanism.values()) {
            for (boolean required : new boolean[]{true, false}) {
                SaslNegotiator n = start(mechanism, required);
                n.abortOnConnectionLost("bad_certificate");
                assertTrue(n.isAborted());
                assertFalse(n.isPending());
                assertTrue(n.getFailureReason().contains("bad_certificate"), n.getFailureReason());
                assertEquals(mechanism == SaslMechanism.EXTERNAL,
                        n.getFailureReason().contains("may not accept the client certificate"), n.getFailureReason());
            }
        }
    }

    @Test
    @Timeout(20)
    public void nothingSecretInTheLog() throws Exception {
        ScramTestServer server = new ScramTestServer("SHA-256", "s3cret");
        SaslNegotiator n = begin(SaslMechanism.SCRAM_SHA_256, false);
        List<String> lines = new ArrayList<>(SaslNegotiator.buildPayload(server.serverFirst(lastMessage())
                .getBytes(StandardCharsets.UTF_8)));
        lines.forEach(line -> feed(n, line));
        lines.addAll(sent);
        for (String line : lines) {
            String masked = OutputThread.maskForLog(line);
            if (line.length() > "AUTHENTICATE SCRAM-SHA-256".length()) {
                assertEquals("AUTHENTICATE <masked>", masked);
            } else {
                assertEquals(line, masked);
            }
        }
        for (SaslMechanism m : SaslMechanism.values()) {
            assertEquals("AUTHENTICATE " + m, SaslNegotiator.maskForLog("AUTHENTICATE " + m));
        }
    }
}
