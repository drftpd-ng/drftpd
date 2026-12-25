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

import java.util.Locale;

/**
 * The SASL mechanisms of server.N.sasl.mechanism in irc.conf.
 */
public enum SaslMechanism {
    /** the password itself, protected by TLS only */
    PLAIN("PLAIN", null),
    /** the TLS client certificate of the connection (server.N.ssl.client_cert), no password */
    EXTERNAL("EXTERNAL", null),
    /** proof of the password without sending it, RFC 7677 */
    SCRAM_SHA_256("SCRAM-SHA-256", "SHA-256"),
    SCRAM_SHA_512("SCRAM-SHA-512", "SHA-512");

    private final String _name;

    private final String _hash;

    SaslMechanism(String name, String hash) {
        _name = name;
        _hash = hash;
    }

    /**
     * @return the mechanism with this name in any case, null when there is none
     */
    public static SaslMechanism parse(String name) {
        String wanted = name.trim().toUpperCase(Locale.ROOT);
        for (SaslMechanism mechanism : values()) {
            if (mechanism._name.equals(wanted)) {
                return mechanism;
            }
        }
        return null;
    }

    public boolean isScram() {
        return _hash != null;
    }

    /**
     * @return false when SCRAM cannot be used with this name and password, see {@link ScramClient#isSupportedText}
     */
    public boolean supports(String username, String password) {
        return !isScram() || ScramClient.isSupportedText(username) && ScramClient.isSupportedText(password);
    }

    /**
     * @return the hash of a SCRAM mechanism, e.g. "SHA-256", null for the others
     */
    String getHash() {
        return _hash;
    }

    /**
     * @return the name used in irc.conf and on IRC, e.g. "SCRAM-SHA-256"
     */
    @Override
    public String toString() {
        return _name;
    }
}
