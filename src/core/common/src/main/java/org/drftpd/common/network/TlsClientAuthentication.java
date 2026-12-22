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

import javax.net.ssl.SSLParameters;
import java.util.Locale;

/**
 * Whether a TLS server asks the client for a certificate (client_authentication).
 */
public enum TlsClientAuthentication {
    /** the client is not asked for a certificate */
    NONE,
    /** the client is asked for a certificate, and may send none */
    OPTIONAL,
    /** a client that sends no certificate is refused */
    REQUIRED;

    public boolean enabled() {
        return this != NONE;
    }

    void configure(SSLParameters parameters) {
        switch (this) {
            case NONE -> { }
            case OPTIONAL -> parameters.setWantClientAuth(true);
            case REQUIRED -> parameters.setNeedClientAuth(true);
        }
    }

    static TlsClientAuthentication parse(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "none" -> NONE;
            case "optional" -> OPTIONAL;
            case "required" -> REQUIRED;
            default -> throw new TlsConfigException("could not resolve ssl client authentication, unknown value ["
                    + value + "], recognised values are [none,optional,required]");
        };
    }
}
