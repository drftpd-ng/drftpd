/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.speedtestnet.master;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.drftpd.speedtestnet.master.SpeedTestLocation.Source.*;
import static org.junit.jupiter.api.Assertions.*;

class SpeedTestLocationTest {

    private static final SlaveLocation NONE = new SlaveLocation();
    private static final SlaveLocation HAND = new SlaveLocation(48.8, 2.3);
    private static final SlaveLocation IPINFO = new SlaveLocation(40.0, -3.7);
    private static final SlaveLocation NEAREST = new SlaveLocation(52.3, 4.8);
    private static final SlaveLocation CACHED = new SlaveLocation(51.0, 5.0);

    private static Supplier<SlaveLocation> counting(AtomicInteger calls, SlaveLocation value) {
        return () -> {
            calls.incrementAndGet();
            return value;
        };
    }

    @Test
    void manualLocationWinsAndNothingIsLookedUp() {
        AtomicInteger geo = new AtomicInteger();
        AtomicInteger near = new AtomicInteger();
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(HAND, false, false, CACHED,
                counting(geo, IPINFO), counting(near, NEAREST));
        assertEquals(MANUAL, r.source());
        assertSame(HAND, r.location());
        assertEquals(0, geo.get());
        assertEquals(0, near.get());
    }

    @Test
    void manualLocationIsNeverReplacedByTheDerivedOne() {
        // -update with ipinfo.io failing (NAT): the hand-set position is kept, the slave is not asked
        AtomicInteger near = new AtomicInteger();
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(HAND, true, false, null,
                () -> NONE, counting(near, NEAREST));
        assertEquals(MANUAL, r.source());
        assertSame(HAND, r.location());
        assertEquals(0, near.get());
    }

    @Test
    void updateLooksTheAddressUpAgain() {
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(HAND, true, false, null,
                () -> IPINFO, () -> NEAREST);
        assertEquals(GEOIP, r.source());
        assertSame(IPINFO, r.location());
    }

    @Test
    void geoipComesBeforeTheNearestServer() {
        AtomicInteger near = new AtomicInteger();
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(NONE, false, false, null,
                () -> IPINFO, counting(near, NEAREST));
        assertEquals(GEOIP, r.source());
        assertEquals(0, near.get());
    }

    @Test
    void privateAddressFallsBackToTheNearestServer() {
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(NONE, false, false, null,
                () -> NONE, () -> NEAREST);
        assertEquals(DERIVED_NEAREST, r.source());
        assertSame(NEAREST, r.location());
    }

    @Test
    void derivedLocationIsReusedUntilUpdate() {
        AtomicInteger near = new AtomicInteger();
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(NONE, false, false, CACHED,
                () -> NONE, counting(near, NEAREST));
        assertEquals(DERIVED_CACHED, r.source());
        assertSame(CACHED, r.location());
        assertEquals(0, near.get());

        // -update: asked again, so a slave that moved is relocated
        r = SpeedTestLocation.resolve(NONE, true, false, CACHED, () -> NONE, counting(near, NEAREST));
        assertEquals(DERIVED_NEAREST, r.source());
        assertSame(NEAREST, r.location());
        assertEquals(1, near.get());
    }

    @Test
    void updateKeepsTheLastDerivedLocationIfTheSlaveCannotAnswer() {
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(NONE, true, false, CACHED,
                () -> NONE, () -> NONE);
        assertEquals(DERIVED_CACHED, r.source());
    }

    @Test
    void slaveAlreadyAskedIsNotAskedAgain() {
        AtomicInteger near = new AtomicInteger();
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(NONE, false, true, null,
                () -> NONE, counting(near, NEAREST));
        assertEquals(UNKNOWN, r.source());
        assertFalse(SpeedTestLocation.isKnown(r.location()));
        assertEquals(0, near.get());
    }

    @Test
    void slaveAlreadyAskedFallsBackToTheCachedDerivedLocation() {
        for (boolean update : new boolean[]{false, true}) {
            AtomicInteger near = new AtomicInteger();
            SpeedTestLocation.Result r = SpeedTestLocation.resolve(NONE, update, true, CACHED,
                    () -> NONE, counting(near, NEAREST));
            assertEquals(DERIVED_CACHED, r.source());
            assertSame(CACHED, r.location());
            assertEquals(0, near.get());
        }
    }

    @Test
    void nothingFoundIsUnknown() {
        SpeedTestLocation.Result r = SpeedTestLocation.resolve(NONE, false, false, null,
                () -> NONE, () -> NONE);
        assertEquals(UNKNOWN, r.source());
        assertFalse(SpeedTestLocation.isKnown(r.location()));
    }
}
