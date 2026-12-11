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
 * that found nothing (or failed) live {@code missMillis}.
 */
public final class SearchCache {
    static final int MAX_ENTRIES = 10000;

    public enum State { HIT, MISS, UNKNOWN }

    public record Lookup(State state, String imdbId, Integer score) {
        static final Lookup UNKNOWN = new Lookup(State.UNKNOWN, null, null);
    }

    private record Entry(String imdbId, Integer score, long expires) {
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

    public synchronized Lookup get(ParsedRelease release) {
        String key = key(release);
        Entry e = _entries.get(key);
        if (e == null) {
            return Lookup.UNKNOWN;
        }
        if (e.expires() <= _clock.getAsLong()) {
            _entries.remove(key);
            return Lookup.UNKNOWN;
        }
        return e.imdbId() == null ? new Lookup(State.MISS, null, null) : new Lookup(State.HIT, e.imdbId(), e.score());
    }

    public void putHit(ParsedRelease release, String imdbId, int score) {
        put(release, new Entry(imdbId, score, _clock.getAsLong() + _hitMillis), _hitMillis);
    }

    public void putMiss(ParsedRelease release) {
        put(release, new Entry(null, null, _clock.getAsLong() + _missMillis), _missMillis);
    }

    private synchronized void put(ParsedRelease release, Entry entry, long ttl) {
        if (ttl <= 0) {
            return;
        }
        String key = key(release);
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
