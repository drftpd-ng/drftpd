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
package org.drftpd.master.network;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.Key;

/**
 * The name and version an FTP client gives with CLNT, kept in the session of its control connection.
 * <p>
 * It is whatever the client claims. It is cleaned before it is stored, so it can be logged, sent to IRC
 * and put in a theme variable as it is.
 * <p>
 * The name is logged at INFO once per login, at login or when CLNT comes later. A client that changes it
 * afterwards gets at most {@value #MAX_CHANGES} more lines.
 */
public final class ClientName {

    public static final int MAX_LENGTH = 64;

    static final int MAX_CHANGES = 3;

    private static final Key<String> NAME = new Key<>(ClientName.class, "name");
    /** The name of the last log line of this login */
    private static final Key<String> LOGGED = new Key<>(ClientName.class, "logged");
    private static final Key<Integer> CHANGES = new Key<>(ClientName.class, "changes");
    private static final Key<Boolean> ANNOUNCED = new Key<>(ClientName.class, "announced");

    private static final Logger logger = LogManager.getLogger(ClientName.class);

    private ClientName() {
    }

    /**
     * Keeps printable ASCII only. That removes CR, LF, control characters (IRC formatting and CTCP
     * included) and every Unicode direction or format character, however the client encoded it (the
     * control connection is read as ISO-8859-1). '$' is removed too: themes replace ${...} also inside
     * the values they insert.
     *
     * @return the cleaned name of at most {@value #MAX_LENGTH} characters, empty if nothing is left
     */
    public static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder name = new StringBuilder(MAX_LENGTH);
        for (int i = 0; i < raw.length() && name.length() < MAX_LENGTH; i++) {
            char c = raw.charAt(i);
            if (c < ' ' || c > '~' || c == '$' || (c == ' ' && name.length() == 0)) {
                continue;
            }
            name.append(c);
        }
        return name.toString().trim();
    }

    /**
     * CLNT was received, before or after the login.
     */
    public static void received(BaseFtpConnection conn, String argument) {
        String name = sanitize(argument);
        if (name.isEmpty()) {
            conn.remove(NAME);
            return;
        }
        conn.setObject(NAME, name);
        if (conn.isAuthenticated()) {
            log(conn, name);
        }
    }

    /**
     * The user of the connection has just logged in.
     */
    public static void loggedIn(BaseFtpConnection conn) {
        conn.remove(LOGGED);
        conn.remove(CHANGES);
        conn.remove(ANNOUNCED);
        String name = get(conn);
        if (!name.isEmpty()) {
            log(conn, name);
        }
    }

    /**
     * @return the name given by the client of this session, empty if it gave none
     */
    public static String get(Session session) {
        return session.getObject(NAME, "");
    }

    /**
     * For the one announce of a login.
     *
     * @return the name the first time it is asked for after a login, null if nobody is logged in, the
     * client gave no name or the name was already taken
     */
    public static String takeForAnnounce(BaseFtpConnection conn) {
        String name = get(conn);
        if (!conn.isAuthenticated() || name.isEmpty() || conn.getObject(ANNOUNCED, false)) {
            return null;
        }
        conn.setObject(ANNOUNCED, true);
        return name;
    }

    private static void log(BaseFtpConnection conn, String name) {
        String logged = conn.getObject(LOGGED, null);
        if (logged == null) {
            logger.info("'{}' uses FTP client '{}'", conn.getUsername(), name);
        } else {
            int changes = conn.getObject(CHANGES, 0);
            if (logged.equals(name) || changes >= MAX_CHANGES) {
                return;
            }
            conn.setObject(CHANGES, changes + 1);
            logger.info("'{}' changed the FTP client name to '{}'", conn.getUsername(), name);
        }
        conn.setObject(LOGGED, name);
    }
}
