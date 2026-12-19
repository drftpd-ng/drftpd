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
package org.drftpd.slave.network;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.network.AsyncCommand;
import org.drftpd.common.network.AsyncCommandArgument;

import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Restricts what the slave accepts from the master's connection to what the master actually sends:
 * <ul>
 *     <li>the list of protocol extensions at the handshake (an unmodifiable list of Strings);</li>
 *     <li>commands: {@link AsyncCommandArgument} and {@link AsyncCommand}, which hold Strings and String arrays.</li>
 * </ul>
 * Any other class is refused before it is created, so the slave never builds objects the protocol does not
 * use. Nesting depth, array sizes and the number of objects in one message are capped as well. A refused
 * object ends the connection, like any other protocol error.
 * <p>
 * The JDK counts objects for the whole stream: {@link FilterInfo#references()} keeps growing across
 * messages, even though the master resets the stream after each one. So the per-message count is kept
 * here: every read from the master goes through {@link #readMessage(ObjectInputStream)}, which marks where
 * the message starts, and the limit applies to the objects read since then.
 * <p>
 * A class the slave does not have at all is not seen by name here (the JDK passes no class for it); it
 * ends the connection with a ClassNotFoundException instead.
 */
public class MasterStreamFilter implements ObjectInputFilter {
    private static final Logger logger = LogManager.getLogger(MasterStreamFilter.class);

    /** The protocol nests at most 3 levels (list, ArrayList, String); leave room without allowing deep graphs. */
    static final long MAX_DEPTH = 8;
    /** Largest array accepted: command arguments and the extension list are short. */
    static final long MAX_ARRAY_LENGTH = 10_000;
    /**
     * Objects in one message (one top-level {@link #readMessage(ObjectInputStream)}), counted from the start of
     * that message, not from the start of the connection: a command holds a handful, the handshake list one
     * per protocol extension.
     */
    static final long MAX_REFERENCES = 20_000;

    // The handshake list: Collections.unmodifiableList(ArrayList) is written as UnmodifiableList
    // (UnmodifiableRandomAccessList replaces itself on write), whose superclass descriptor is
    // UnmodifiableCollection. ArrayList checks its backing Object[] with the filter while reading.
    private static final Set<Class<?>> ALLOWED = Set.of(
            String.class,
            String[].class,
            Object[].class,
            ArrayList.class,
            Collections.unmodifiableList(new ArrayList<>()).getClass(),
            Collections.unmodifiableList(new java.util.LinkedList<>()).getClass(),
            Collections.unmodifiableCollection(List.of()).getClass(),
            // the commands: only these two exact classes, a subclass could bring its own readObject or fields
            AsyncCommandArgument.class,
            AsyncCommand.class);

    // Only the thread reading the stream calls readMessage() and checkInput(), one message after the other.
    // The fields are volatile anyway, in case the handshake and the command loop run on different threads.
    /** Set when a message starts: the next check records where it starts in the stream's object count. */
    private volatile boolean _messageStarting = true;
    /** The stream's object count just before the current message. */
    private volatile long _countBeforeMessage = 0;

    /**
     * Installs a new filter on the stream: this one, combined with a JVM-wide filter (-Djdk.serialFilter) if
     * the operator set one, so that filter can only refuse more. Read from the stream with
     * {@link #readMessage(ObjectInputStream)} on the returned filter.
     *
     * @return the filter installed on the stream, to read each message through
     */
    public static MasterStreamFilter install(ObjectInputStream in) {
        MasterStreamFilter own = new MasterStreamFilter();
        ObjectInputFilter global = ObjectInputFilter.Config.getSerialFilter();
        in.setObjectInputFilter(global == null ? own : ObjectInputFilter.merge(own, global));
        return own;
    }

    /**
     * Reads one message (one top-level object) from a stream this filter is installed on, counting its objects
     * from zero. Every read from the master must go through here, otherwise the count runs on from the previous
     * messages and a long-lived connection ends up refused.
     */
    public Object readMessage(ObjectInputStream in) throws IOException, ClassNotFoundException {
        startMessage();
        return in.readObject();
    }

    /** The next object checked is the first one of a new message. */
    void startMessage() {
        _messageStarting = true;
    }

    @Override
    public Status checkInput(FilterInfo info) {
        long references = info.references();
        if (_messageStarting) {
            // The first check of a message is for its top-level object (or its class), which the JDK has just
            // counted. A top-level String or null is never checked: the next message then sets its own start.
            _messageStarting = false;
            _countBeforeMessage = Math.max(0, references - 1);
        }
        long inMessage = references - _countBeforeMessage;
        if (info.depth() > MAX_DEPTH) {
            return refuse("depth " + info.depth());
        }
        if (inMessage > MAX_REFERENCES) {
            return refuse(inMessage + " objects in one message");
        }
        if (info.arrayLength() > MAX_ARRAY_LENGTH) {
            return refuse("array of " + info.arrayLength() + " elements");
        }
        Class<?> clazz = info.serialClass();
        if (clazz == null) {
            // only the limits above apply to a check without a class (back references, block data)
            return Status.UNDECIDED;
        }
        if (isAllowed(clazz)) {
            return Status.ALLOWED;
        }
        return refuse("class " + clazz.getName());
    }

    static boolean isAllowed(Class<?> clazz) {
        return ALLOWED.contains(clazz);
    }

    private static Status refuse(String what) {
        logger.error("Refused {} from the master connection: not part of the master/slave protocol", what);
        return Status.REJECTED;
    }
}
