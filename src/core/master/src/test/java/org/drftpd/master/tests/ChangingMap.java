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
package org.drftpd.master.tests;

import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.dynamicdata.KeyedMap;

import java.util.AbstractCollection;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The data of a user, group or inode, to which another thread adds a key each time somebody goes through it. */
@SuppressWarnings("serial")
public class ChangingMap extends KeyedMap<Key<?>, Object> {

    private final transient List<Thread> _changes = new ArrayList<>();
    private transient volatile Thread _reader;

    public ChangingMap() {
        for (int i = 0; i < 5; i++) {
            setObject(new Key<>(ChangingMap.class, "value" + i), "v" + i);
        }
    }

    /** From now on a key is added whenever this thread goes through the map. */
    public void changeWhenReadBy(Thread reader) {
        _reader = reader;
    }

    /** Waits for the added keys, and checks that there are some and that none is lost. */
    public void checkChanges() throws InterruptedException {
        _reader = null;
        assertFalse(_changes.isEmpty(), "nothing was added");
        for (Thread change : _changes) {
            change.join(20000);
            assertFalse(change.isAlive(), "deadlock");
        }
        for (int i = 0; i < _changes.size(); i++) {
            assertEquals(1, getObjectInteger(new Key<>(ChangingMap.class, "added" + i)));
        }
    }

    private void addKey() {
        Key<Integer> added = new Key<>(ChangingMap.class, "added" + _changes.size());
        Thread change = new Thread(() -> incrementInt(added), "change");
        _changes.add(change);
        change.start();
        try {
            // without the lock the key is added by now, with it the change waits for the reader
            change.join(100);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> Iterator<T> changing(Iterator<T> entries) {
        return new Iterator<>() {
            private boolean _changed;

            @Override
            public boolean hasNext() {
                return entries.hasNext();
            }

            @Override
            public T next() {
                T next = entries.next();
                if (!_changed && Thread.currentThread() == _reader) {
                    _changed = true;
                    addKey();
                }
                return next;
            }
        };
    }

    private <T> Set<T> changing(Set<T> entries) {
        return new AbstractSet<>() {
            @Override
            public Iterator<T> iterator() {
                return changing(entries.iterator());
            }

            @Override
            public int size() {
                return entries.size();
            }
        };
    }

    @Override
    public Set<Map.Entry<Key<?>, Object>> entrySet() {
        return changing(super.entrySet());
    }

    @Override
    public Set<Key<?>> keySet() {
        return changing(super.keySet());
    }

    @Override
    public Collection<Object> values() {
        Collection<Object> values = super.values();
        return new AbstractCollection<>() {
            @Override
            public Iterator<Object> iterator() {
                return changing(values.iterator());
            }

            @Override
            public int size() {
                return values.size();
            }
        };
    }
}
