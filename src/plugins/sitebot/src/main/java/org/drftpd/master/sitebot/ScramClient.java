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

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import javax.security.sasl.SaslException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * The client side of one SCRAM login (RFC 5802, RFC 7677), without channel binding. It only builds and checks the
 * messages, {@link SaslNegotiator} sends them. The messages of the exception never contain a secret.
 */
final class ScramClient {

    /** Lowest iteration count accepted, the minimum of RFC 7677: fewer make the password easier to guess. */
    static final int MIN_ITERATIONS = 4096;

    /**
     * Highest iteration count accepted, so that a server cannot keep the CPU busy: about a second of work, well
     * within {@link SaslNegotiator#DEFAULT_TIMEOUT_MILLIS}.
     */
    static final int MAX_ITERATIONS = 1_000_000;

    /** GS2 header: no channel binding, no authzid. */
    private static final String GS2_HEADER = "n,,";

    private final String _hash;
    private final String _password;
    private final String _nonce;
    private final String _clientFirstBare;
    private byte[] _serverSignature;

    ScramClient(SaslMechanism mechanism, String username, String password) {
        this(mechanism, username, password, newNonce());
    }

    /** With a given nonce, for the test vectors. */
    ScramClient(SaslMechanism mechanism, String username, String password, String nonce) {
        if (!isSupportedText(username) || !isSupportedText(password)) {
            throw new IllegalArgumentException("Only printable ASCII is supported with SCRAM");
        }
        _hash = mechanism.getHash();
        _password = password;
        _nonce = nonce;
        _clientFirstBare = "n=" + username.replace("=", "=3D").replace(",", "=2C") + ",r=" + nonce;
    }

    /**
     * SCRAM needs names and passwords prepared with SASLprep (RFC 4013). That leaves printable ASCII as it is and
     * refuses control characters. Anything else is not supported, instead of failing with a wrong password.
     */
    static boolean isSupportedText(String text) {
        return text.chars().allMatch(c -> c >= 0x20 && c < 0x7F);
    }

    private static String newNonce() {
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        return Base64.getEncoder().encodeToString(random);
    }

    String clientFirst() {
        return GS2_HEADER + _clientFirstBare;
    }

    /**
     * @param serverFirst r=nonce,s=salt,i=iterations, optionally followed by extensions
     * @return the client-final-message
     * @throws SaslException if the message is not valid or its values are not acceptable
     */
    String clientFinal(String serverFirst) throws SaslException {
        String[] fields = serverFirst.split(",", -1);
        if (fields.length < 3 || !fields[0].startsWith("r=") || !fields[1].startsWith("s=")
                || !fields[2].startsWith("i=")) {
            throw new SaslException("malformed SCRAM challenge");
        }
        String nonce = fields[0].substring(2);
        if (!nonce.startsWith(_nonce) || nonce.length() == _nonce.length()
                || !nonce.chars().allMatch(c -> c > 0x20 && c < 0x7F)) {
            throw new SaslException("the nonce of the server does not extend ours");
        }
        byte[] salt = decodeBase64(fields[1].substring(2));
        if (salt.length == 0) {
            throw new SaslException("the salt of the server is empty");
        }
        int iterations = parseIterations(fields[2].substring(2));

        String withoutProof = "c=" + encodeBase64(GS2_HEADER.getBytes(StandardCharsets.US_ASCII)) + ",r=" + nonce;
        String authMessage = _clientFirstBare + "," + serverFirst + "," + withoutProof;
        try {
            byte[] saltedPassword = saltedPassword(salt, iterations);
            byte[] clientKey = hmac(saltedPassword, "Client Key");
            byte[] storedKey = MessageDigest.getInstance(_hash).digest(clientKey);
            byte[] proof = hmac(storedKey, authMessage);
            for (int i = 0; i < proof.length; i++) {
                proof[i] ^= clientKey[i];
            }
            _serverSignature = hmac(hmac(saltedPassword, "Server Key"), authMessage);
            return withoutProof + ",p=" + encodeBase64(proof);
        } catch (GeneralSecurityException e) {
            throw new SaslException("SCRAM with " + _hash + " is not available in this Java runtime", e);
        }
    }

    /**
     * Checks that the server knows the password too.
     *
     * @param serverFinal v=signature or e=error, optionally followed by extensions
     * @throws SaslException if it does not
     */
    void verifyServerFinal(String serverFinal) throws SaslException {
        String field = serverFinal.split(",", 2)[0];
        if (field.matches("e=[A-Za-z0-9-]{1,64}")) {
            throw new SaslException("the server refused the login: " + field.substring(2));
        }
        if (_serverSignature == null || !field.startsWith("v=")) {
            throw new SaslException("malformed SCRAM result");
        }
        if (!MessageDigest.isEqual(_serverSignature, decodeBase64(field.substring(2)))) {
            throw new SaslException("the signature of the server is wrong, it does not know the password");
        }
    }

    private static int parseIterations(String value) throws SaslException {
        // at most 9 digits, so that it fits in an int
        int iterations = value.matches("[1-9][0-9]{0,8}") ? Integer.parseInt(value) : 0;
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new SaslException("the iteration count of the server is not between " + MIN_ITERATIONS + " and "
                    + MAX_ITERATIONS);
        }
        return iterations;
    }

    private byte[] saltedPassword(byte[] salt, int iterations) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(_password.toCharArray(), salt, iterations,
                MessageDigest.getInstance(_hash).getDigestLength() * 8);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmac" + _hash.replace("-", ""))
                    .generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private byte[] hmac(byte[] key, String text) throws GeneralSecurityException {
        String algorithm = "Hmac" + _hash.replace("-", "");
        Mac mac = Mac.getInstance(algorithm);
        mac.init(new SecretKeySpec(key, algorithm));
        return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String encodeBase64(byte[] data) {
        return Base64.getEncoder().encodeToString(data);
    }

    /** Strict: the padding must be there too, which the decoder of the JDK does not ask for. */
    static byte[] decodeBase64(String text) throws SaslException {
        try {
            byte[] data = Base64.getDecoder().decode(text);
            if (encodeBase64(data).equals(text)) {
                return data;
            }
        } catch (IllegalArgumentException e) {
            // the same error as below
        }
        throw new SaslException("invalid base64");
    }
}
