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

import java.io.ObjectInputFilter;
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
 * A class the slave does not have at all is not seen by name here (the JDK passes no class for it); it
 * ends the connection with a ClassNotFoundException instead.
 */
public class MasterStreamFilter implements ObjectInputFilter {
    private static final Logger logger = LogManager.getLogger(MasterStreamFilter.class);

    /** The protocol nests at most 3 levels (list, ArrayList, String); leave room without allowing deep graphs. */
    static final long MAX_DEPTH = 8;
    /** Largest array accepted: command arguments and the extension list are short. */
    static final long MAX_ARRAY_LENGTH = 10_000;
    /** Objects in one message: the master resets the stream after each one, and a command holds a handful. */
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

    /**
     * The filter to install: this one, combined with a JVM-wide filter (-Djdk.serialFilter) if the operator
     * set one, so that filter can only refuse more.
     */
    public static ObjectInputFilter create() {
        ObjectInputFilter own = new MasterStreamFilter();
        ObjectInputFilter global = ObjectInputFilter.Config.getSerialFilter();
        return global == null ? own : ObjectInputFilter.merge(own, global);
    }

    @Override
    public Status checkInput(FilterInfo info) {
        if (info.depth() > MAX_DEPTH) {
            return refuse("depth " + info.depth());
        }
        if (info.references() > MAX_REFERENCES) {
            return refuse(info.references() + " objects in one message");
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
