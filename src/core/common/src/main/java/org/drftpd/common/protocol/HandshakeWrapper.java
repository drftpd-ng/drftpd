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
package org.drftpd.common.protocol;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;

/**
 * HandshakeWrapper is the object which is serialized by the slave and
 * unserialized by master in order to check if the handshake was successful or not.
 *
 * <p>
 * It also carries the DrFTPD and Java versions of the slave, so the master knows them as soon
 * as the slave connects. A slave older than these fields sends none of them: the master then
 * reads {@code null} and reports the version as unknown. The addresses of bind.data.ip follow the same rule.
 *
 * @author fr0w
 * @version $Id$
 */
public class HandshakeWrapper implements Serializable {
    /**
     * The value Java computed for this class before the version fields were added. Keeping it
     * lets an old slave talk to a new master and a new slave talk to an old master: adding
     * fields is a compatible change as long as the serialVersionUID stays the same.
     */
    private static final long serialVersionUID = 1132945343705718899L;

    private boolean _status;
    private Exception _exception;
    private String _drftpdVersion;
    private String _drftpdCommit;
    private String _javaVersion;
    private String _dataAddresses;

    /**
     * @return true if *all* plugins were found on the slave-side
     * false if there's was a problem while handshaking.
     */
    public boolean pluginStatus() {
        return _status;
    }

    /**
     * If there was a problem, it's most likely an exception were thrown.
     *
     * @return the thrown Exception.
     * @throws IllegalStateException if no exceptions were thrown.
     */
    public Exception getException() {
        if (!_status)
            return _exception;

        throw new IllegalStateException("No exception were thrown");
    }

    /**
     * Set the thrown Exception.
     *
     * @param e
     * @see #getException()
     */
    public void setException(Exception e) {
        _exception = e;
    }

    /**
     * Sets the status of the handshake.
     *
     * @param status
     * @see #pluginStatus()
     */
    public void setPluginStatus(boolean status) {
        _status = status;
    }

    /**
     * Fills in the versions of the running slave.
     *
     * @param drftpdVersion the DrFTPD version, for example {@code 5.0.0-SNAPSHOT}
     * @param drftpdCommit  the abbreviated git commit, or an empty string if unknown
     * @param javaVersion   the Java version, for example {@code 25.0.1}
     */
    public void setVersions(String drftpdVersion, String drftpdCommit, String javaVersion) {
        _drftpdVersion = drftpdVersion;
        _drftpdCommit = drftpdCommit;
        _javaVersion = javaVersion;
    }

    /** @return the DrFTPD version of the slave, or null if the slave did not send it */
    public String getDrftpdVersion() {
        return _drftpdVersion;
    }

    /** @return the git commit of the slave build, or null if the slave did not send it */
    public String getDrftpdCommit() {
        return _drftpdCommit;
    }

    /** @return the Java version of the slave, or null if the slave did not send it */
    public String getJavaVersion() {
        return _javaVersion;
    }

    /** Most addresses of bind.data.ip a slave sends, and a master accepts. */
    public static final int MAX_DATA_ADDRESSES = 16;

    /** Longest text of {@link #getDataAddresses()}: each address is 45 characters at most, plus a comma. */
    public static final int MAX_DATA_ADDRESSES_LENGTH = MAX_DATA_ADDRESSES * 46;

    /**
     * The addresses of bind.data.ip (docs/rfc/0008-bind-addresses-per-role.md, open question 6).
     *
     * @param dataAddresses IP address literals separated by a comma, without spaces, or null when bind.data.ip is
     *                      unset or means all interfaces
     */
    public void setDataAddresses(String dataAddresses) {
        _dataAddresses = dataAddresses;
    }

    /**
     * @return what the slave sent as the addresses of its bind.data.ip, or null when it sent none (they are not set,
     * or the slave is older than this field). This text is not checked: the master parses it before any use. When it
     * is longer than {@link #MAX_DATA_ADDRESSES_LENGTH} it was too long, and may have been cut
     */
    public String getDataAddresses() {
        return _dataAddresses;
    }

    /**
     * Longest version text kept when the handshake is read. Real values are a few dozen characters at most;
     * the master cleans and shortens them further for display. The cut is made in {@code readObject}, so
     * the values this object holds, and passes on, are never longer than this. It does not limit the read
     * itself: the full text from the peer is read into memory first, like any String on the connection,
     * and is bounded only by what the stream allows (a JVM-wide serial filter, if the operator set one).
     */
    public static final int MAX_VERSION_LENGTH = 256;

    /**
     * Reads the fields as usual, then cuts the version texts to {@link #MAX_VERSION_LENGTH}: the fields are
     * bounded once this returns, the strings read before the cut are not. An older peer sends no version
     * fields and no data addresses: they stay null. Adding this method does not change the stream format.
     */
    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
        in.defaultReadObject();
        _drftpdVersion = limit(_drftpdVersion);
        _drftpdCommit = limit(_drftpdCommit);
        _javaVersion = limit(_javaVersion);
        // one character over the limit is kept, so that the master sees it was too long: a cut address could be
        // another valid address
        if (_dataAddresses != null && _dataAddresses.length() > MAX_DATA_ADDRESSES_LENGTH + 1) {
            _dataAddresses = _dataAddresses.substring(0, MAX_DATA_ADDRESSES_LENGTH + 1);
        }
    }

    /** @return the value cut to {@link #MAX_VERSION_LENGTH} characters, without splitting a surrogate pair */
    static String limit(String value) {
        if (value == null || value.length() <= MAX_VERSION_LENGTH) {
            return value;
        }
        int end = MAX_VERSION_LENGTH;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end);
    }

    public String toString() {
        return getClass().getName() + "[pluginStatus=" + pluginStatus() + "]";
    }
}
