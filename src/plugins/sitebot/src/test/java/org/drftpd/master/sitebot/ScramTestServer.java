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
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * The server side of a SCRAM login for tests, written independently of {@link ScramClient} (own PBKDF2). It checks the
 * proof of the client.
 */
class ScramTestServer {

    private static final byte[] SALT = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

    private final String _hash;
    private final byte[] _saltedPassword;
    private String _clientFirstBare;
    private String _serverFirst;

    ScramTestServer(String hash, String password) throws Exception {
        _hash = hash;
        byte[] block = hmac(password.getBytes(StandardCharsets.UTF_8),
                ByteBuffer.allocate(SALT.length + 4).put(SALT).putInt(1).array());
        byte[] result = block.clone();
        for (int i = 1; i < 4096; i++) {
            block = hmac(password.getBytes(StandardCharsets.UTF_8), block);
            xor(result, block);
        }
        _saltedPassword = result;
    }

    String serverFirst(String clientFirst) {
        _clientFirstBare = clientFirst.substring("n,,".length());
        _serverFirst = "r=" + clientFirst.substring(clientFirst.indexOf(",r=") + 3) + "server,s="
                + Base64.getEncoder().encodeToString(SALT) + ",i=4096";
        return _serverFirst;
    }

    /** @return the server-final-message, e=invalid-proof if the client does not know the password */
    String serverFinal(String clientFinal) throws Exception {
        int p = clientFinal.lastIndexOf(",p=");
        byte[] auth = (_clientFirstBare + "," + _serverFirst + "," + clientFinal.substring(0, p))
                .getBytes(StandardCharsets.UTF_8);
        byte[] storedKey = hash(hmac(_saltedPassword, "Client Key".getBytes(StandardCharsets.UTF_8)));
        byte[] clientKey = Base64.getDecoder().decode(clientFinal.substring(p + 3));
        xor(clientKey, hmac(storedKey, auth));
        if (!MessageDigest.isEqual(storedKey, hash(clientKey))) {
            return "e=invalid-proof";
        }
        byte[] serverKey = hmac(_saltedPassword, "Server Key".getBytes(StandardCharsets.UTF_8));
        return "v=" + Base64.getEncoder().encodeToString(hmac(serverKey, auth));
    }

    private static void xor(byte[] target, byte[] other) {
        for (int i = 0; i < target.length; i++) {
            target[i] ^= other[i];
        }
    }

    private byte[] hash(byte[] data) throws Exception {
        return MessageDigest.getInstance(_hash).digest(data);
    }

    private byte[] hmac(byte[] key, byte[] data) throws Exception {
        String algorithm = "Hmac" + _hash.replace("-", "");
        Mac mac = Mac.getInstance(algorithm);
        mac.init(new SecretKeySpec(key, algorithm));
        return mac.doFinal(data);
    }
}
