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

import java.util.function.Supplier;

/**
 * Decides where the location of a slave comes from, in this order: lat/lon set by hand, ipinfo.io
 * (from the PASV address), then the position of the nearest speedtest.net server asked from the slave
 * (a slave behind NAT). The last one is derived, never written to lat/lon: it is kept in memory only,
 * so lat/lon always mean "set by hand (or by ipinfo.io)".
 */
final class SpeedTestLocation {

    enum Source {
        /** lat/lon slave properties. */
        MANUAL,
        /** ipinfo.io, from the PASV address. */
        GEOIP,
        /** Derived from the nearest server earlier, kept in memory. */
        DERIVED_CACHED,
        /** Derived from the nearest server just asked from the slave. */
        DERIVED_NEAREST,
        /** Not found. */
        UNKNOWN
    }

    record Result(SlaveLocation location, Source source) {
    }

    private SpeedTestLocation() {
    }

    static boolean isKnown(SlaveLocation location) {
        return location != null && (location.getLatitude() != 0 || location.getLongitude() != 0);
    }

    /**
     * @param manual          lat/lon properties of the slave, 0/0 if not set
     * @param update          the -update option: look the location up again
     * @param askedSlave      the slave was already asked for its servers (and failed): do not ask it again,
     *                        use the cached derived location if there is one
     * @param cachedDerived   derived location kept in memory for this slave, may be null
     * @param geoip           ipinfo.io lookup, only called when needed
     * @param nearestFromSlave location of the nearest server asked from the slave, only called when needed
     */
    static Result resolve(SlaveLocation manual, boolean update, boolean askedSlave, SlaveLocation cachedDerived,
                          Supplier<SlaveLocation> geoip, Supplier<SlaveLocation> nearestFromSlave) {
        if (isKnown(manual) && !update) {
            return new Result(manual, Source.MANUAL);
        }
        SlaveLocation fromGeoip = geoip.get();
        if (isKnown(fromGeoip)) {
            return new Result(fromGeoip, Source.GEOIP);
        }
        if (isKnown(manual)) {
            return new Result(manual, Source.MANUAL);
        }
        if (askedSlave) {
            // the slave just failed to answer: do not ask it again, but the last known area is better than nothing
            return isKnown(cachedDerived) ? new Result(cachedDerived, Source.DERIVED_CACHED)
                    : new Result(new SlaveLocation(), Source.UNKNOWN);
        }
        if (isKnown(cachedDerived) && !update) {
            return new Result(cachedDerived, Source.DERIVED_CACHED);
        }
        SlaveLocation nearest = nearestFromSlave.get();
        if (isKnown(nearest)) {
            return new Result(nearest, Source.DERIVED_NEAREST);
        }
        if (isKnown(cachedDerived)) {
            // the slave could not be asked right now: the last known area is better than nothing
            return new Result(cachedDerived, Source.DERIVED_CACHED);
        }
        return new Result(new SlaveLocation(), Source.UNKNOWN);
    }
}
