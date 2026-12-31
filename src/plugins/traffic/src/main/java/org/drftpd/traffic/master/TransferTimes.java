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
package org.drftpd.traffic.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The x.stalltime and x.grace keys of traffic.conf, in seconds. Missing means off. An invalid value is
 * logged and the key is ignored, so it can never make a type act more often than without it.
 */
final class TransferTimes {

    private static final Logger logger = LogManager.getLogger(TransferTimes.class);

    static final int MIN_STALL_SECONDS = 5;

    /* a TLS upload reaches the slave in records of 16 KB, a slow client takes this long for one of them */
    static final long MIN_UPLOAD_STALL_MILLIS = 30_000;

    /* a download moves in the steps in which the send buffer of the slave empties */
    static final long MIN_DOWNLOAD_STALL_MILLIS = 60_000;

    static final int MAX_SECONDS = 3600;

    private TransferTimes() {
    }

    /**
     * @return the value in milliseconds, 0 = off
     */
    static long parse(String value, int min, String key, String typeName) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            int seconds = Integer.parseInt(value.trim());
            if (seconds == 0) {
                return 0L;
            }
            if (seconds >= min && seconds <= MAX_SECONDS) {
                return seconds * 1000L;
            }
        } catch (NumberFormatException e) {
            // logged below
        }
        logger.warn("Invalid {}={} of traffic type '{}' (use 0 or {}-{} seconds), ignoring the key",
                key, value, typeName, min, MAX_SECONDS);
        return 0L;
    }
}
