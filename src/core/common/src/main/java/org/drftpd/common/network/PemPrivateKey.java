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

import javax.crypto.Cipher;
import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Reads a private key from a PEM file, in the formats OpenSSL writes: PKCS#8 (plain or encrypted) and the older
 * RSA, EC and DSA formats (plain, or encrypted with a DEK-Info header).
 * <p>
 * The Java runtime only reads PKCS#8, so the older formats are wrapped in it.
 */
public final class PemPrivateKey {

    private static final String BEGIN = "-----BEGIN ";
    private static final String DASHES = "-----";

    private static final int INTEGER = 0x02;
    private static final int OCTET_STRING = 0x04;
    private static final int OBJECT_ID = 0x06;
    private static final int SEQUENCE = 0x30;
    /** [0], the curve in an EC private key */
    private static final int EC_PARAMETERS = 0xA0;

    // encoded object identifiers of the key types, with their tag and length
    private static final byte[] RSA = HexFormat.of().parseHex("06092a864886f70d010101"); // 1.2.840.113549.1.1.1
    private static final byte[] EC = HexFormat.of().parseHex("06072a8648ce3d0201"); // 1.2.840.10045.2.1
    private static final byte[] DSA = HexFormat.of().parseHex("06072a8648ce380401"); // 1.2.840.10040.4.1
    private static final byte[] NULL = {0x05, 0x00};
    private static final byte[] VERSION_0 = {INTEGER, 0x01, 0x00};

    private PemPrivateKey() {
    }

    /**
     * @param passphrase used when the key is encrypted, may be empty
     * @throws TlsConfigException if the file is missing or holds no key this class can read
     */
    static PrivateKey read(Path path, char[] passphrase) {
        String file = path.toAbsolutePath().toString();
        try {
            return parse(Files.readAllLines(path, StandardCharsets.UTF_8).stream().map(String::trim).toList(), file,
                    passphrase);
        } catch (NoSuchFileException e) {
            throw new TlsConfigException("private key file [" + file + "] does not exist", e);
        } catch (IOException e) {
            throw new TlsConfigException("private key file [" + file + "] cannot be parsed", e);
        }
    }

    /**
     * @param lines      the content of the file, without white space around the lines
     * @param file       the name of the file, for the messages
     * @param passphrase used when the key is encrypted, may be empty
     * @throws TlsConfigException if the lines hold no key this class can read
     */
    public static PrivateKey parse(List<String> lines, String file, char[] passphrase) {
        try {
            int begin = nextBlock(lines, 0);
            // OpenSSL can write the parameters of an EC or DSA key before the key, which holds them as well
            while (begin >= 0 && lines.get(begin).endsWith(" PARAMETERS" + DASHES)) {
                begin = nextBlock(lines, begin + 1);
            }
            if (begin < 0) {
                throw new TlsConfigException("Error parsing Private Key [" + file + "], file is empty");
            }
            String header = lines.get(begin);
            String label = header.substring(BEGIN.length(), Math.max(BEGIN.length(), header.length() - DASHES.length()));
            int end = lines.subList(begin, lines.size()).indexOf("-----END " + label + DASHES);
            if (end < 0) {
                throw new IOException("Malformed PEM file, PEM footer is invalid or missing");
            }
            List<String> body = lines.subList(begin + 1, begin + end);
            return switch (label) {
                case "PRIVATE KEY" -> fromPkcs8(decode(body));
                case "ENCRYPTED PRIVATE KEY" -> fromPkcs8(decryptPkcs8(decode(body), passphrase));
                case "RSA PRIVATE KEY" -> fromPkcs8(wrapRsa(decodeOpenSsl(body, passphrase)));
                case "EC PRIVATE KEY" -> fromPkcs8(wrapEc(decodeOpenSsl(body, passphrase)));
                case "DSA PRIVATE KEY" -> fromPkcs8(wrapDsa(decodeOpenSsl(body, passphrase)));
                default -> throw new TlsConfigException("error parsing Private Key [" + file
                        + "], file does not contain a supported key format");
            };
        } catch (IOException | GeneralSecurityException e) {
            throw new TlsConfigException("private key file [" + file + "] cannot be parsed", e);
        }
    }

    private static int nextBlock(List<String> lines, int from) {
        for (int i = from; i < lines.size(); i++) {
            if (lines.get(i).startsWith(BEGIN)) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] decode(List<String> lines) throws IOException {
        try {
            return Base64.getDecoder().decode(String.join("", lines));
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed PEM file, the key is not valid base64", e);
        }
    }

    private static PrivateKey fromPkcs8(byte[] pkcs8) throws IOException, GeneralSecurityException {
        Der info = new Der(pkcs8).enter(SEQUENCE);
        info.read(INTEGER);
        String algorithm = oidToString(info.enter(SEQUENCE).read(OBJECT_ID));
        KeyFactory factory;
        try {
            factory = KeyFactory.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new GeneralSecurityException("Error parsing key algorithm identifier. Algorithm with OID ["
                    + algorithm + "] is not supported", e);
        }
        return factory.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
    }

    private static byte[] decryptPkcs8(byte[] encrypted, char[] passphrase)
            throws IOException, GeneralSecurityException {
        EncryptedPrivateKeyInfo info = new EncryptedPrivateKeyInfo(encrypted);
        String algorithm = info.getAlgName();
        if (algorithm.equals("PBES2") || algorithm.equals("1.2.840.113549.1.5.13")) {
            // the name of the actual algorithm, such as PBEWithHmacSHA256AndAES_256, is only in the parameters
            algorithm = info.getAlgParameters().toString();
        }
        SecretKey key;
        Cipher cipher;
        try {
            key = SecretKeyFactory.getInstance(algorithm).generateSecret(new PBEKeySpec(passphrase));
            cipher = Cipher.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new GeneralSecurityException("PKCS#8 Private Key is encrypted with unsupported algorithm ["
                    + algorithm + "]", e);
        }
        cipher.init(Cipher.DECRYPT_MODE, key, info.getAlgParameters());
        return info.getKeySpec(cipher).getEncoded();
    }

    /** The body of an RSA, EC or DSA block: headers (RFC 1421) when it is encrypted, then the key. */
    private static byte[] decodeOpenSsl(List<String> body, char[] passphrase)
            throws IOException, GeneralSecurityException {
        Map<String, String> headers = new HashMap<>();
        for (String line : body) {
            int colon = line.indexOf(':');
            if (colon >= 0) {
                headers.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
            }
        }
        byte[] content = decode(body.stream().filter(line -> line.indexOf(':') < 0).toList());
        if (!"4,ENCRYPTED".equals(headers.get("Proc-Type"))) {
            return content;
        }
        String dekInfo = headers.get("DEK-Info");
        if (dekInfo == null) {
            throw new IOException("Malformed PEM File, DEK-Info header is missing");
        }
        String[] cipherAndIv = dekInfo.split(",");
        if (cipherAndIv.length != 2) {
            throw new IOException("Malformed PEM file, DEK-Info PEM header is invalid");
        }
        byte[] iv;
        try {
            iv = HexFormat.of().parseHex(cipherAndIv[1].trim());
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed PEM file, DEK-Info IV is invalid", e);
        }
        if (iv.length < 8) {
            throw new IOException("Malformed PEM file, DEK-Info IV is invalid");
        }
        String algorithm;
        int keyLength;
        switch (cipherAndIv[0].trim()) {
            case "DES-CBC" -> {
                algorithm = "DES";
                keyLength = 8;
            }
            case "DES-EDE3-CBC" -> {
                algorithm = "DESede";
                keyLength = 24;
            }
            case "AES-128-CBC" -> {
                algorithm = "AES";
                keyLength = 16;
            }
            case "AES-192-CBC" -> {
                algorithm = "AES";
                keyLength = 24;
            }
            case "AES-256-CBC" -> {
                algorithm = "AES";
                keyLength = 32;
            }
            default -> throw new GeneralSecurityException("Private Key encrypted with unsupported algorithm ["
                    + cipherAndIv[0] + "]");
        }
        Cipher cipher = Cipher.getInstance(algorithm + "/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(openSslKey(passphrase, iv, keyLength), algorithm),
                new IvParameterSpec(iv));
        return cipher.doFinal(content);
    }

    /** How OpenSSL derives the key from the passphrase in this format: chained MD5, salted with 8 bytes of the IV. */
    private static byte[] openSslKey(char[] passphrase, byte[] iv, int length) throws GeneralSecurityException {
        ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(passphrase));
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        ByteBuffer key = ByteBuffer.allocate(length);
        while (key.hasRemaining()) {
            md5.update(encoded.duplicate());
            md5.update(iv, 0, 8);
            byte[] digest = md5.digest();
            key.put(digest, 0, Math.min(digest.length, key.remaining()));
            md5.update(digest);
        }
        return key.array();
    }

    private static byte[] wrapRsa(byte[] key) {
        return pkcs8(RSA, NULL, key);
    }

    private static byte[] wrapEc(byte[] key) throws IOException {
        Der ec = new Der(key).enter(SEQUENCE);
        ec.read(INTEGER);
        ec.read(OCTET_STRING);
        return pkcs8(EC, ec.read(EC_PARAMETERS), key);
    }

    private static byte[] wrapDsa(byte[] key) throws IOException {
        Der dsa = new Der(key).enter(SEQUENCE);
        dsa.read(INTEGER);
        byte[] p = dsa.read(INTEGER);
        byte[] q = dsa.read(INTEGER);
        byte[] g = dsa.read(INTEGER);
        dsa.read(INTEGER); // the public key
        byte[] x = dsa.read(INTEGER);
        return pkcs8(DSA, der(SEQUENCE, der(INTEGER, p), der(INTEGER, q), der(INTEGER, g)), der(INTEGER, x));
    }

    private static byte[] pkcs8(byte[] algorithm, byte[] parameters, byte[] key) {
        return der(SEQUENCE, VERSION_0, der(SEQUENCE, algorithm, parameters), der(OCTET_STRING, key));
    }

    private static byte[] der(int tag, byte[]... contents) {
        int length = Arrays.stream(contents).mapToInt(c -> c.length).sum();
        ByteArrayOutputStream out = new ByteArrayOutputStream(length + 6);
        out.write(tag);
        if (length < 0x80) {
            out.write(length);
        } else {
            int bytes = (Integer.SIZE - Integer.numberOfLeadingZeros(length) + 7) / 8;
            out.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) {
                out.write(length >> (8 * i));
            }
        }
        for (byte[] content : contents) {
            out.writeBytes(content);
        }
        return out.toByteArray();
    }

    private static String oidToString(byte[] oid) {
        StringBuilder sb = new StringBuilder();
        long value = 0;
        for (byte b : oid) {
            value = value << 7 | b & 0x7F;
            if (b >= 0) {
                if (sb.isEmpty()) {
                    long first = Math.min(value / 40, 2);
                    sb.append(first).append('.').append(value - 40 * first);
                } else {
                    sb.append('.').append(value);
                }
                value = 0;
            }
        }
        return sb.toString();
    }

    /** Just enough of a DER reader for the structures above. */
    private static final class Der {
        private final ByteBuffer _data;

        Der(byte[] data) {
            _data = ByteBuffer.wrap(data);
        }

        Der enter(int tag) throws IOException {
            return new Der(read(tag));
        }

        /** @return the content of the next element, which must have this tag */
        byte[] read(int tag) throws IOException {
            if (_data.remaining() < 2 || (_data.get() & 0xFF) != tag) {
                throw new IOException("Malformed key, expected an element with tag " + tag);
            }
            int length = _data.get() & 0xFF;
            if (length >= 0x80) {
                int bytes = length & 0x7F;
                if (bytes == 0 || bytes > 3 || bytes > _data.remaining()) {
                    throw new IOException("Malformed key, invalid length");
                }
                length = 0;
                for (int i = 0; i < bytes; i++) {
                    length = length << 8 | _data.get() & 0xFF;
                }
            }
            if (length > _data.remaining()) {
                throw new IOException("Malformed key, it is cut short");
            }
            byte[] content = new byte[length];
            _data.get(content);
            return content;
        }
    }
}
