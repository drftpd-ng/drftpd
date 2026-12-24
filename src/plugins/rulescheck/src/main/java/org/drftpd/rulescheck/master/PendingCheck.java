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
package org.drftpd.rulescheck.master;

import java.io.Serializable;

/**
 * A release whose packaging result is not final yet, as saved in userdata/rulescheck.json. Immutable.
 */
@SuppressWarnings("serial")
public class PendingCheck implements Serializable {

    private String _path;
    private long _token;
    private String _username;
    private long _due;
    private int _retries;
    private boolean _missing;

    /** For the json reader */
    public PendingCheck() {
    }

    /**
     * @param token    the time of the provisional result stored on the directory. A directory without that result is
     *                 not the release this entry was made for (wiped and made again, or checked since). For a
     *                 release handed over to autonuke: a number no other entry has
     * @param username the user who completed the race
     * @param due      when the result becomes final
     */
    PendingCheck(String path, long token, String username, long due) {
        this(path, token, username, due, 0, false);
    }

    private PendingCheck(String path, long token, String username, long due, int retries, boolean missing) {
        _path = path;
        _token = token;
        _username = username;
        _due = due;
        _retries = retries;
        _missing = missing;
    }

    PendingCheck at(String path) {
        return new PendingCheck(path, _token, _username, _due, _retries, _missing);
    }

    /** Later, because files were added since */
    PendingCheck postponed(long due) {
        return new PendingCheck(_path, _token, _username, due, _retries, false);
    }

    /** Later, because the files could not be judged */
    PendingCheck retried(long due) {
        return new PendingCheck(_path, _token, _username, due, _retries + 1, false);
    }

    /** Later, because the directory was not there: the event of a rename can still be on its way */
    PendingCheck missed(long due) {
        return new PendingCheck(_path, _token, _username, due, _retries, true);
    }

    String getPath() {
        return _path;
    }

    long getToken() {
        return _token;
    }

    String getUsername() {
        return _username;
    }

    long getDue() {
        return _due;
    }

    int getRetries() {
        return _retries;
    }

    boolean isMissing() {
        return _missing;
    }
}
