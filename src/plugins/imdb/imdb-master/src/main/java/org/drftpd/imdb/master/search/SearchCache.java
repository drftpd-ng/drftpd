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
package org.drftpd.imdb.master.search;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * In-memory cache of name searches by normalised (title, year), so the 720p, 1080p and 2160p
 * releases of one movie cost one search (RFC 0002, part 5). Hits live {@code hitMillis}, searches
 * that found nothing (or failed) live {@code missMillis}. The string-keyed methods let other lookups
 * (OMDb details by IMDB id) reuse the same bounded, expiring cache with an arbitrary value.
 */
public final class SearchCache {
    static final int MAX_ENTRIES = 10000;

    public enum State { HIT, MISS, UNKNOWN }

    public record Lookup(State state, String imdbId, Integer score, Object value) {
        static final Lookup UNKNOWN = new Lookup(State.UNKNOWN, null, null, null);

        public Lookup(State state, String imdbId, Integer score) {
            this(state, imdbId, score, null);
        }
    }

    private record Entry(String imdbId, Integer score, Object value, boolean hit, long expires) {
    }

    private final long _hitMillis;
    private final long _missMillis;
    private final LongSupplier _clock;
    private final LinkedHashMap<String, Entry> _entries = new LinkedHashMap<>();

    public SearchCache(long hitMillis, long missMillis, LongSupplier clock) {
        _hitMillis = hitMillis;
        _missMillis = missMillis;
        _clock = clock;
    }

    static String key(ParsedRelease release) {
        return TitleNormalizer.normalize(release.title()) + "|" + (release.year() == null ? "" : release.year());
    }

    public Lookup get(ParsedRelease release) {
        return get(key(release));
    }

    /** @param key any string key, see {@link #putValue} */
    public synchronized Lookup get(String key) {
        Entry e = _entries.get(key);
        if (e == null) {
            return Lookup.UNKNOWN;
        }
        if (e.expires() <= _clock.getAsLong()) {
            _entries.remove(key);
            return Lookup.UNKNOWN;
        }
        return e.hit() ? new Lookup(State.HIT, e.imdbId(), e.score(), e.value()) : new Lookup(State.MISS, null, null);
    }

    public void putHit(ParsedRelease release, String imdbId, int score) {
        put(key(release), new Entry(imdbId, score, null, true, _clock.getAsLong() + _hitMillis), _hitMillis);
    }

    public void putMiss(ParsedRelease release) {
        putMiss(key(release));
    }

    /** Caches a value under a string key for the hit lifetime (a get returns it as {@link Lookup#value()}) */
    public void putValue(String key, Object value) {
        put(key, new Entry(null, null, value, true, _clock.getAsLong() + _hitMillis), _hitMillis);
    }

    /** Caches "nothing" under a string key for the miss lifetime */
    public void putMiss(String key) {
        put(key, new Entry(null, null, null, false, _clock.getAsLong() + _missMillis), _missMillis);
    }

    private synchronized void put(String key, Entry entry, long ttl) {
        if (ttl <= 0) {
            return;
        }
        _entries.remove(key);
        _entries.put(key, entry);
        if (_entries.size() > MAX_ENTRIES) {
            long now = _clock.getAsLong();
            _entries.values().removeIf(e -> e.expires() <= now);
            Iterator<Map.Entry<String, Entry>> it = _entries.entrySet().iterator();
            while (_entries.size() > MAX_ENTRIES && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    public synchronized int size() {
        return _entries.size();
    }
}
