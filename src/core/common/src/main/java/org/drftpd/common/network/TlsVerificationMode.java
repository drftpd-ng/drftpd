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

import java.util.Locale;

/**
 * What is checked of the certificate of the remote end (verification_mode).
 */
public enum TlsVerificationMode {
    /** nothing */
    NONE,
    /** the certificate is signed by a trusted certificate authority */
    CERTIFICATE,
    /** like CERTIFICATE, and the certificate is valid for the host connected to */
    FULL;

    public boolean isCertificateVerificationEnabled() {
        return this != NONE;
    }

    public boolean isHostnameVerificationEnabled() {
        return this == FULL;
    }

    static TlsVerificationMode parse(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "none" -> NONE;
            case "certificate" -> CERTIFICATE;
            case "full" -> FULL;
            default -> throw new TlsConfigException("could not resolve ssl client verification mode, unknown value ["
                    + value + "], recognised values are [none,certificate,full]");
        };
    }
}
