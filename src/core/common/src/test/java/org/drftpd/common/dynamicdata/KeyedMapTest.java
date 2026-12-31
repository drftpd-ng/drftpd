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
package org.drftpd.common.dynamicdata;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The data of a user is read and changed by several threads at the same time. */
public class KeyedMapTest {

    private static final Key<Integer> ADDED = new Key<>(KeyedMapTest.class, "added");

    private final KeyedMap<Key<?>, Object> _map = new KeyedMap<>();
    private Thread _change;

    /** Adds a key to the map from another thread, as soon as the copy asks for the hash code of this one. */
    private final class CopiedKey extends Key<Integer> {
        private boolean _armed;

        private CopiedKey(String name) {
            super(KeyedMapTest.class, name);
        }

        @Override
        public int hashCode() {
            if (_armed && _change == null) {
                _change = new Thread(() -> _map.incrementInt(ADDED), "change");
                _change.start();
                try {
                    // without the lock the key is added by now, with it the change waits for the copy
                    _change.join(500);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            return super.hashCode();
        }
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (_change != null) {
            _change.join(20000);
            assertFalse(_change.isAlive(), "deadlock");
        }
    }

    private void fill() {
        for (int i = 0; i < 5; i++) {
            CopiedKey key = new CopiedKey("key" + i);
            _map.setObject(key, i);
            key._armed = true;
        }
    }

    @Test
    public void aKeyAddedDuringGetAllObjectsDoesNotBreakIt() throws Exception {
        fill();
        Map<Key<?>, Object> copy = _map.getAllObjects();
        assertEquals(5, copy.size());
        _change.join(20000);
        assertEquals(1, _map.getObjectInteger(ADDED), "the change is not lost");
        assertFalse(copy.containsKey(ADDED), "the copy does not change any more");
    }

    @Test
    public void aKeyAddedDuringTheCopyConstructorDoesNotBreakIt() {
        fill();
        assertEquals(5, new KeyedMap<>(_map).size());
    }

    @Test
    public void setAllObjectsCopiesFromAMapThatChanges() {
        fill();
        KeyedMap<Key<?>, Object> target = new KeyedMap<>();
        target.setAllObjects(_map);
        assertEquals(5, target.size());
    }
}
