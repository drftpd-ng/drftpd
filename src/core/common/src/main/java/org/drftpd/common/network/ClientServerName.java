/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.common.network;

/**
 * The name of the server that a TLS client sends when it connects (server_name, RFC 6066).
 * <p>
 * It has to be a host name, but some FTP clients send the address they connect to. Java refuses the
 * connection when that is an IPv6 address ("Illegal server name"). DrFTPD has one key and never looks at
 * the name, so Java is told to ignore it.
 */
public final class ClientServerName {

    /** Setting of Java: TLS extensions that are ignored when Java is the TLS server */
    static final String PROPERTY = "jdk.tls.server.disableExtensions";

    private static final String SERVER_NAME = "server_name";

    private ClientServerName() {
    }

    /**
     * Has to be called before the first use of TLS: Java reads the setting once. Extensions that are already
     * set (with -D) stay ignored too. TLS connections that DrFTPD makes itself are not affected.
     */
    public static void ignore() {
        System.setProperty(PROPERTY, withServerName(System.getProperty(PROPERTY)));
    }

    static String withServerName(String current) {
        if (current == null || current.isBlank()) {
            return SERVER_NAME;
        }
        for (String extension : current.split(",")) {
            if (extension.trim().equals(SERVER_NAME)) {
                return current;
            }
        }
        return current + "," + SERVER_NAME;
    }
}
