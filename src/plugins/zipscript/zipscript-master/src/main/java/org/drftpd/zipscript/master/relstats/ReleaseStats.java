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
package org.drftpd.zipscript.master.relstats;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * The uploads of one release, kept as JSON text in the plugin data of its directory, and what is summed up
 * from them. Text rather than a class of this plugin: an older DrFTPD, or one without the plugin, can
 * still load the directory.
 */
public final class ReleaseStats {

    /** Key of the untyped plugin data of the directory */
    public static final String KEY = "zipscript.relstats";

    static final int MAX_UPLOADS = 5000;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /**
     * One upload.
     *
     * @param bytes  size of the file
     * @param millis how long the transfer took
     * @param end    when it ended, in ms since 1970
     */
    public record Upload(String file, String user, String group, long bytes, long millis, long end, String slave) {
    }

    /** A user or a group. {@code speed} is in bytes per second. */
    public record Position(String name, int files, long bytes, long speed) {
    }

    /**
     * @param first   when the first upload started
     * @param last    when the last one ended
     * @param speed   bytes per second of the transfers, all of them taken together
     * @param peak    speed of the fastest single file
     * @param users   most bytes first
     * @param groups  most bytes first
     * @param slaves  names of the slaves which received files
     */
    public record Summary(long first, long last, long bytes, int files, long speed, long peak,
                          List<Position> users, List<Position> groups, List<String> slaves) {
    }

    private int v = 1;
    private List<Upload> uploads = new ArrayList<>();
    /* names listed in the .sfv, null if the release has none */
    private Set<String> members;

    public ReleaseStats() {
    }

    /**
     * @return the stored data, null if the text is not readable
     */
    public static ReleaseStats parse(String json) {
        try {
            ReleaseStats stats = GSON.fromJson(json, ReleaseStats.class);
            if (stats == null || stats.uploads == null) {
                return null;
            }
            stats.uploads.removeIf(u -> u == null || u.file() == null || u.user() == null);
            return stats;
        } catch (JsonParseException e) {
            return null;
        }
    }

    public String toJson() {
        return GSON.toJson(this);
    }

    /** Records an upload, a new one of the same file replaces the old one. */
    public void add(Upload upload) {
        uploads.removeIf(u -> u.file().equals(upload.file()));
        if (uploads.size() < MAX_UPLOADS) {
            uploads.add(upload);
        }
    }

    /** Forgets the uploads of files which are not in the directory (deleted as bad, for example). */
    public void retain(Set<String> files) {
        uploads.removeIf(u -> !files.contains(u.file()));
    }

    /**
     * @param sfvNames the files the .sfv lists, null if there is none
     */
    public void setMembers(Set<String> sfvNames) {
        members = sfvNames == null ? null : new TreeSet<>(sfvNames);
    }

    public boolean isEmpty() {
        return uploads.isEmpty();
    }

    /**
     * @return the group the user had when uploading, null if unknown
     */
    public String groupOf(String user) {
        return uploads.stream().filter(u -> u.user().equals(user)).map(Upload::group).findFirst().orElse(null);
    }

    /**
     * With an .sfv only the files it lists count, as for the race stats; without one, every upload.
     *
     * @return null if nothing counts
     */
    public Summary summary() {
        List<Upload> counted = uploads.stream().filter(u -> members == null || members.contains(u.file())).toList();
        if (counted.isEmpty()) {
            return null;
        }
        long first = Long.MAX_VALUE;
        long last = 0;
        long peak = 0;
        Set<String> slaves = new TreeSet<>();
        for (Upload u : counted) {
            first = Math.min(first, u.end() - u.millis());
            last = Math.max(last, u.end());
            peak = Math.max(peak, speed(u.bytes(), u.millis()));
            if (u.slave() != null) {
                slaves.add(u.slave());
            }
        }
        Position total = positions(counted, u -> "").get(0);
        return new Summary(first, last, total.bytes(), total.files(), total.speed(), peak,
                positions(counted, Upload::user), positions(counted, u -> u.group() == null ? "" : u.group()),
                new ArrayList<>(slaves));
    }

    private static List<Position> positions(List<Upload> uploads, Function<Upload, String> name) {
        Map<String, long[]> sums = new LinkedHashMap<>();
        for (Upload u : uploads) {
            long[] sum = sums.computeIfAbsent(name.apply(u), k -> new long[3]);
            sum[0]++;
            sum[1] += u.bytes();
            sum[2] += u.millis();
        }
        List<Position> result = new ArrayList<>();
        sums.forEach((n, sum) -> result.add(new Position(n, (int) sum[0], sum[1], speed(sum[1], sum[2]))));
        result.sort(Comparator.comparingLong(Position::bytes).reversed().thenComparing(Position::name));
        return result;
    }

    static long speed(long bytes, long millis) {
        return millis <= 0 ? 0 : (long) (bytes * 1000.0 / millis);
    }
}
