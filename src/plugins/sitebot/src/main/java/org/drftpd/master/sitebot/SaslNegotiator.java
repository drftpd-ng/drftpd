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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.security.sasl.SaslException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * IRCv3 capability negotiation (CAP LS 302 / REQ / END) and SASL
 * authentication state machine (one configured {@link SaslMechanism}, never another one) used while the sitebot registers with a server.
 * <p>
 * This class performs no I/O: the caller feeds it every line received from the
 * server during registration and sends the lines it returns. It guarantees that
 * {@code CAP END} is emitted exactly once on every path that ends the negotiation
 * while the server is holding registration (success, failure, SASL not offered,
 * {@code CAP NAK}, timeout), unless SASL is required and failed, in which case
 * {@link #isAborted()} becomes true and the caller must drop the connection.
 * <p>
 * With SCRAM the login only succeeds after the server proved that it knows the password too.
 *
 * @see <a href="https://ircv3.net/specs/extensions/capability-negotiation">Capability negotiation</a>
 * @see <a href="https://ircv3.net/specs/extensions/sasl-3.1">SASL 3.1</a>
 */
public class SaslNegotiator {

    private static final Logger logger = LogManager.getLogger(SaslNegotiator.class);

    /** Default time allowed for the whole CAP/SASL exchange. */
    public static final long DEFAULT_TIMEOUT_MILLIS = 30000L;

    /** Maximum length of a single AUTHENTICATE payload chunk (SASL 3.1). */
    static final int CHUNK_SIZE = 400;

    /** Maximum length of a message of the server, all chunks together. SCRAM needs a few hundred. */
    static final int MAX_CHALLENGE_LENGTH = 4096;

    public enum State {
        /** start() not called yet. */
        NEW,
        /** CAP LS 302 sent, waiting for (the last line of) the LS reply. */
        CAP_LS,
        /** CAP REQ :sasl sent, waiting for ACK/NAK. */
        CAP_REQ,
        /** AUTHENTICATE <mechanism> sent, waiting for "AUTHENTICATE +". */
        AUTH_MECHANISM,
        /** SCRAM: first message sent, waiting for the challenge of the server. */
        SCRAM_CHALLENGE,
        /** SCRAM: proof sent, waiting for the signature of the server. */
        SCRAM_SIGNATURE,
        /** Credentials sent (SCRAM: and the server's signature verified), waiting for 903 or a failure numeric. */
        AUTH_RESULT,
        /** Finished: authenticated, CAP END sent. */
        SUCCEEDED,
        /** Finished without authentication, registration continues (CAP END sent if needed). */
        FAILED,
        /** Finished without authentication, and SASL is required or the connection is lost: the caller must disconnect. */
        ABORTED
    }

    /** Outcome of handing one server line to the negotiator. */
    public static final class Result {
        private final boolean _consumed;
        private final List<String> _toSend;

        Result(boolean consumed, List<String> toSend) {
            _consumed = consumed;
            _toSend = toSend;
        }

        /** True when the line belonged to the CAP/SASL exchange and must not be processed further. */
        public boolean isConsumed() {
            return _consumed;
        }

        /** Raw lines (without CRLF) to send to the server, in order. */
        public List<String> getLinesToSend() {
            return _toSend;
        }
    }

    private static final Result IGNORED = new Result(false, Collections.emptyList());

    private final SaslMechanism _mechanism;
    private final String _username;
    private final String _password;
    private final boolean _required;
    private final long _timeoutMillis;

    private State _state = State.NEW;
    private long _deadline;
    private boolean _capEndSent = false;
    private final StringBuilder _lsCaps = new StringBuilder();
    private String _failureReason;
    private String _account;
    private ScramClient _scram;
    /** the chunks of the message the server is sending */
    private final StringBuilder _challenge = new StringBuilder();

    /** For SASL PLAIN. */
    public SaslNegotiator(String username, String password, boolean required, long timeoutMillis) {
        this(SaslMechanism.PLAIN, username, password, required, timeoutMillis);
    }

    /**
     * @param username with EXTERNAL the account to log in to, null or empty to let the server find it
     * @param password not used with EXTERNAL
     */
    public SaslNegotiator(SaslMechanism mechanism, String username, String password, boolean required,
                          long timeoutMillis) {
        if (mechanism != SaslMechanism.EXTERNAL
                && (username == null || username.isEmpty() || password == null || password.isEmpty())) {
            throw new IllegalArgumentException("SASL username and password must both be set");
        }
        _mechanism = mechanism;
        _username = username;
        _password = password;
        _required = required;
        _timeoutMillis = timeoutMillis;
    }

    /**
     * Starts the negotiation.
     *
     * @return the lines to send before NICK/USER (after PASS, if any)
     */
    public List<String> start(long now) {
        if (_state != State.NEW) {
            throw new IllegalStateException("Negotiation already started");
        }
        _state = State.CAP_LS;
        _deadline = now + _timeoutMillis;
        return List.of("CAP LS 302");
    }

    public State getState() {
        return _state;
    }

    /** True while the exchange is still running. */
    public boolean isPending() {
        return _state == State.CAP_LS || _state == State.CAP_REQ
                || _state == State.AUTH_MECHANISM || _state == State.SCRAM_CHALLENGE
                || _state == State.SCRAM_SIGNATURE || _state == State.AUTH_RESULT;
    }

    public boolean isAuthenticated() {
        return _state == State.SUCCEEDED;
    }

    /** True when SASL failed and is required, or the connection is lost: the caller must close the connection. */
    public boolean isAborted() {
        return _state == State.ABORTED;
    }

    public boolean isCapEndSent() {
        return _capEndSent;
    }

    public String getFailureReason() {
        return _failureReason;
    }

    /** Account name reported by 900 RPL_LOGGEDIN, if any. */
    public String getAccount() {
        return _account;
    }

    /** Milliseconds left before {@link #checkTimeout(long)} fires, never negative. */
    public long millisUntilTimeout(long now) {
        return Math.max(0L, _deadline - now);
    }

    /**
     * Must be called when no line arrived before the deadline.
     *
     * @return the lines to send (CAP END when falling back), empty when nothing to do
     */
    public List<String> checkTimeout(long now) {
        if (!isPending() || now < _deadline) {
            return Collections.emptyList();
        }
        return fail("SASL negotiation timed out after " + _timeoutMillis + "ms", true);
    }

    /**
     * Must be called when the connection ended while {@link #isPending()}: a SASL failure, required or not. During
     * EXTERNAL that is most likely the server refusing the client certificate.
     *
     * @param detail what happened to the connection
     */
    public void abortOnConnectionLost(String detail) {
        _failureReason = "connection lost during SASL " + _mechanism + (_mechanism == SaslMechanism.EXTERNAL
                ? ", the server may not accept the client certificate: " : ": ") + detail;
        _state = State.ABORTED;
        if (_required) {
            logger.error("{}; sasl.required=true, disconnecting", _failureReason);
        }
    }

    /**
     * Handles one line received from the server.
     */
    public Result handleLine(String rawLine, long now) {
        if (_state == State.NEW || rawLine == null) {
            return IGNORED;
        }
        List<String> params = new ArrayList<>();
        String command = parse(rawLine, params);
        if (command == null) {
            return IGNORED;
        }
        if (!isPending()) {
            // what the server still sends of an exchange we gave up is of no use to the caller
            return new Result(command.equals("AUTHENTICATE"), Collections.emptyList());
        }

        switch (command) {
            case "CAP":
                return new Result(true, handleCap(params));
            case "AUTHENTICATE":
                return new Result(true, handleAuthenticate(params));
            case "001":
                // The server ignored CAP and completed registration: it does not support capability negotiation.
                // No CAP END is needed (nor wise: it would only produce an error).
                fail("server completed registration without capability negotiation (no CAP support)", false);
                return IGNORED;
            case "421":
            case "451":
                // 421 ERR_UNKNOWNCOMMAND / 451 ERR_NOTREGISTERED for CAP: no CAP support, registration not held.
                // While waiting for the LS reply any 421/451 counts, as some servers answer a bare
                // ":srv 451 * :You have not registered" without naming the command.
                if (_state == State.CAP_LS
                        || (params.size() >= 2 && params.get(1).equalsIgnoreCase("CAP"))) {
                    fail("server does not support capability negotiation (" + command + ")", false);
                    return new Result(true, Collections.emptyList());
                }
                return IGNORED;
            case "410":
                // ERR_INVALIDCAPCMD
                return new Result(true, fail("server rejected CAP command (410)", true));
            case "900":
                // RPL_LOGGEDIN <nick> <nick>!<ident>@<host> <account> :You are now logged in as <user>
                if (params.size() >= 3) {
                    _account = params.get(2);
                }
                logger.info("SASL: logged in as account [{}]", _account);
                return new Result(true, Collections.emptyList());
            case "901":
                // RPL_LOGGEDOUT
                return new Result(true, Collections.emptyList());
            case "903":
                // RPL_SASLSUCCESS
                if (_mechanism.isScram() && _state != State.AUTH_RESULT) {
                    return new Result(true, failUnverified(command));
                }
                if (_state == State.AUTH_RESULT || _state == State.AUTH_MECHANISM) {
                    _state = State.SUCCEEDED;
                    logger.info("SASL authentication successful");
                    return new Result(true, capEnd());
                }
                return new Result(true, Collections.emptyList());
            case "907":
                // ERR_SASLALREADY: we are already authenticated, nothing more to do.
                if (_mechanism.isScram() && _state != State.AUTH_RESULT) {
                    return new Result(true, failUnverified(command));
                }
                _state = State.SUCCEEDED;
                logger.info("SASL: already authenticated");
                return new Result(true, capEnd());
            case "908":
                // RPL_SASLMECHS: informational, a 904 follows.
                logger.warn("SASL: server supports mechanisms [{}] only", params.size() >= 2 ? params.get(1) : "");
                return new Result(true, Collections.emptyList());
            case "902":
            case "904":
            case "905":
            case "906":
                String text = params.isEmpty() ? "" : params.get(params.size() - 1);
                return new Result(true, fail("SASL authentication failed (" + command + ": " + text + ")", true));
            default:
                return IGNORED;
        }
    }

    private List<String> handleCap(List<String> params) {
        // CAP <target> <subcommand> [*] :<caps>
        if (params.size() < 2) {
            return Collections.emptyList();
        }
        String sub = params.get(1).toUpperCase(Locale.ROOT);
        switch (sub) {
            case "LS": {
                if (_state != State.CAP_LS) {
                    return Collections.emptyList();
                }
                boolean more = params.size() >= 4 && params.get(2).equals("*");
                String caps = params.size() >= 3 ? params.get(params.size() - 1) : "";
                if (_lsCaps.length() > 0) {
                    _lsCaps.append(' ');
                }
                _lsCaps.append(caps);
                if (more) {
                    return Collections.emptyList();
                }
                return onCapLsComplete(_lsCaps.toString());
            }
            case "ACK": {
                if (_state != State.CAP_REQ) {
                    return Collections.emptyList();
                }
                String caps = params.size() >= 3 ? params.get(params.size() - 1) : "";
                if (containsCap(caps, "sasl") != null) {
                    _state = State.AUTH_MECHANISM;
                    return List.of("AUTHENTICATE " + _mechanism);
                }
                return fail("server did not acknowledge the sasl capability", true);
            }
            case "NAK":
                if (_state != State.CAP_REQ) {
                    return Collections.emptyList();
                }
                return fail("server refused the sasl capability (CAP NAK)", true);
            default:
                // NEW, DEL, LIST... are irrelevant here
                return Collections.emptyList();
        }
    }

    private List<String> onCapLsComplete(String caps) {
        String value = containsCap(caps, "sasl");
        if (value == null) {
            return fail("server does not offer the sasl capability", true);
        }
        if (!value.isEmpty()) {
            boolean offered = false;
            for (String mech : value.split(",")) {
                if (mech.trim().equalsIgnoreCase(_mechanism.toString())) {
                    offered = true;
                    break;
                }
            }
            if (!offered) {
                return fail("server does not offer SASL " + _mechanism + " (offered: " + value + ")", true);
            }
        }
        _state = State.CAP_REQ;
        return List.of("CAP REQ :sasl");
    }

    private List<String> handleAuthenticate(List<String> params) {
        if (_state == State.SCRAM_CHALLENGE || _state == State.SCRAM_SIGNATURE) {
            return handleScramMessage(params.isEmpty() ? "" : params.get(0));
        }
        if (_state != State.AUTH_MECHANISM) {
            return Collections.emptyList();
        }
        if (!params.isEmpty() && params.get(0).equals("+")) {
            if (_mechanism.isScram()) {
                _state = State.SCRAM_CHALLENGE;
                _scram = new ScramClient(_mechanism, _username, _password);
                return buildPayload(_scram.clientFirst().getBytes(StandardCharsets.UTF_8));
            }
            _state = State.AUTH_RESULT;
            if (_mechanism == SaslMechanism.EXTERNAL) {
                return buildPayload(_username == null ? new byte[0] : _username.getBytes(StandardCharsets.UTF_8));
            }
            return buildPlainPayload(_username, _password);
        }
        if (_mechanism != SaslMechanism.PLAIN) {
            return failExchange("unexpected answer to AUTHENTICATE " + _mechanism);
        }
        // Unexpected challenge for PLAIN: abort the exchange, the server answers with 906.
        _state = State.AUTH_RESULT;
        return List.of("AUTHENTICATE *");
    }

    /** Collects the chunks of a SCRAM message of the server and answers it when it is complete. */
    private List<String> handleScramMessage(String chunk) {
        if (chunk.length() > CHUNK_SIZE || _challenge.length() + chunk.length() > MAX_CHALLENGE_LENGTH) {
            return failExchange("the SCRAM message of the server is too long");
        }
        if (!chunk.equals("+")) {
            _challenge.append(chunk);
            if (chunk.length() == CHUNK_SIZE) {
                return Collections.emptyList();
            }
        }
        String encoded = _challenge.toString();
        _challenge.setLength(0);
        try {
            String message = new String(ScramClient.decodeBase64(encoded), StandardCharsets.UTF_8);
            if (_state == State.SCRAM_CHALLENGE) {
                String answer = _scram.clientFinal(message);
                _state = State.SCRAM_SIGNATURE;
                return buildPayload(answer.getBytes(StandardCharsets.UTF_8));
            }
            _scram.verifyServerFinal(message);
            _state = State.AUTH_RESULT;
            return List.of("AUTHENTICATE +");
        } catch (SaslException e) {
            return failExchange("SASL " + _mechanism + " failed: " + e.getMessage());
        }
    }

    private List<String> failUnverified(String command) {
        return failExchange("server reported a successful login (" + command
                + ") without proving that it knows the password");
    }

    /** Gives up an exchange the server has not ended: whatever it answers, this is a failure. */
    private List<String> failExchange(String reason) {
        List<String> lines = new ArrayList<>();
        if (!_required) {
            lines.add("AUTHENTICATE *");
        }
        lines.addAll(fail(reason, true));
        return lines;
    }

    /**
     * Ends the negotiation without authentication.
     *
     * @param needCapEnd whether the server is holding registration and needs CAP END
     */
    private List<String> fail(String reason, boolean needCapEnd) {
        _failureReason = reason;
        if (_required) {
            _state = State.ABORTED;
            logger.error("{}; sasl.required=true, disconnecting", reason);
            return Collections.emptyList();
        }
        _state = State.FAILED;
        logger.warn("{}; continuing registration without SASL", reason);
        return needCapEnd ? capEnd() : Collections.emptyList();
    }

    private List<String> capEnd() {
        if (_capEndSent) {
            return Collections.emptyList();
        }
        _capEndSent = true;
        return List.of("CAP END");
    }

    /**
     * Builds the AUTHENTICATE lines for SASL PLAIN: authzid NUL authcid NUL password with an empty authzid.
     */
    static List<String> buildPlainPayload(String username, String password) {
        byte[] user = username.getBytes(StandardCharsets.UTF_8);
        byte[] pass = password.getBytes(StandardCharsets.UTF_8);
        byte[] raw = new byte[user.length + pass.length + 2];
        raw[0] = 0;
        System.arraycopy(user, 0, raw, 1, user.length);
        raw[user.length + 1] = 0;
        System.arraycopy(pass, 0, raw, user.length + 2, pass.length);
        return buildPayload(raw);
    }

    /**
     * Builds the AUTHENTICATE lines for one message: base64, split in 400 byte chunks, followed by
     * "AUTHENTICATE +" when the last chunk is exactly 400 bytes long or the message is empty.
     */
    static List<String> buildPayload(byte[] raw) {
        String encoded = Base64.getEncoder().encodeToString(raw);

        List<String> lines = new ArrayList<>();
        for (int i = 0; i < encoded.length(); i += CHUNK_SIZE) {
            lines.add("AUTHENTICATE " + encoded.substring(i, Math.min(encoded.length(), i + CHUNK_SIZE)));
        }
        if (encoded.length() % CHUNK_SIZE == 0) {
            lines.add("AUTHENTICATE +");
        }
        return lines;
    }

    /**
     * Masks AUTHENTICATE payloads and the PASS argument (server password) so credentials never
     * reach the logs.
     */
    public static String maskForLog(String line) {
        if (line == null) {
            return null;
        }
        int start = 0;
        // skip optional tags and prefix
        while (start < line.length() && (line.charAt(start) == '@' || line.charAt(start) == ':')) {
            int sp = line.indexOf(' ', start);
            if (sp < 0) {
                return line;
            }
            start = sp + 1;
        }
        if (line.regionMatches(true, start, "AUTHENTICATE ", 0, 13)) {
            String arg = line.substring(start + 13).trim();
            if (arg.equals("+") || arg.equals("*") || SaslMechanism.parse(arg) != null) {
                return line;
            }
            return line.substring(0, start + 13) + "<masked>";
        }
        if (line.regionMatches(true, start, "PASS ", 0, 5)) {
            return line.substring(0, start + 5) + "<masked>";
        }
        return line;
    }

    /**
     * Returns the value of the capability (empty string when it has none) or null when absent.
     */
    private static String containsCap(String caps, String name) {
        for (String cap : caps.trim().split(" +")) {
            if (cap.isEmpty()) {
                continue;
            }
            String key = cap;
            String value = "";
            int eq = cap.indexOf('=');
            if (eq >= 0) {
                key = cap.substring(0, eq);
                value = cap.substring(eq + 1);
            }
            if (key.equalsIgnoreCase(name)) {
                return value;
            }
        }
        return null;
    }

    /**
     * Minimal IRC line parser: strips tags and prefix, fills params (trailing included) and
     * returns the upper-cased command, or null for an empty line.
     */
    static String parse(String line, List<String> params) {
        int pos = 0;
        int len = line.length();
        if (pos < len && line.charAt(pos) == '@') {
            int sp = line.indexOf(' ', pos);
            if (sp < 0) {
                return null;
            }
            pos = sp + 1;
        }
        while (pos < len && line.charAt(pos) == ' ') {
            pos++;
        }
        if (pos < len && line.charAt(pos) == ':') {
            int sp = line.indexOf(' ', pos);
            if (sp < 0) {
                return null;
            }
            pos = sp + 1;
        }
        String command = null;
        while (pos < len) {
            while (pos < len && line.charAt(pos) == ' ') {
                pos++;
            }
            if (pos >= len) {
                break;
            }
            if (command != null && line.charAt(pos) == ':') {
                params.add(line.substring(pos + 1));
                break;
            }
            int sp = line.indexOf(' ', pos);
            String token = sp < 0 ? line.substring(pos) : line.substring(pos, sp);
            if (command == null) {
                command = token.toUpperCase(Locale.ROOT);
            } else {
                params.add(token);
            }
            pos = sp < 0 ? len : sp + 1;
        }
        return command;
    }
}
