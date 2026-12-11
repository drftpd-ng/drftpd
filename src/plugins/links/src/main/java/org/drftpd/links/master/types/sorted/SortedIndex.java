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
package org.drftpd.links.master.types.sorted;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * In-memory map of the links of one SORTED view, link path to target, so that a delete or a
 * rename anywhere on the site does not list the whole view tree. Built once from the VFS on
 * first use and kept up to date by {@link Sorted}. Not thread-safe: callers hold the lock.
 */
public class SortedIndex {

    private final TreeMap<String, Set<String>> _byTarget = new TreeMap<>();
    private final Map<String, String> _byLink = new HashMap<>();
    /** {@link SortedValues#foldKey} of a value directory name to its name as it exists */
    private final Map<String, String> _valueDirs = new HashMap<>();

    /**
     * @return the name of the value directory to use for {@code value}: an existing one whose
     * name equals it ignoring case, else {@code value} itself, which is recorded (first spelling kept)
     */
    public String valueDir(String value) {
        return _valueDirs.computeIfAbsent(SortedValues.foldKey(value), k -> value);
    }

    /** Forgets a value directory (removed from the VFS), if {@code name} is the recorded spelling. */
    public void removeValueDir(String name) {
        _valueDirs.remove(SortedValues.foldKey(name), name);
    }

    /** Records that the link at {@code linkPath} points to {@code target} (replacing its previous target). */
    public void put(String linkPath, String target) {
        remove(linkPath);
        _byLink.put(linkPath, target);
        _byTarget.computeIfAbsent(target, k -> new LinkedHashSet<>()).add(linkPath);
    }

    /** Forgets the link at {@code linkPath}. */
    public void remove(String linkPath) {
        String target = _byLink.remove(linkPath);
        if (target != null) {
            Set<String> links = _byTarget.get(target);
            if (links != null) {
                links.remove(linkPath);
                if (links.isEmpty()) {
                    _byTarget.remove(target);
                }
            }
        }
    }

    /** @return the paths of the links pointing exactly to {@code target} */
    public List<String> linksTo(String target) {
        Set<String> links = _byTarget.get(target);
        return links == null ? new ArrayList<>() : new ArrayList<>(links);
    }

    /** @return link path to target, for the links pointing to {@code dirPath} or inside it */
    public Map<String, String> linksUnder(String dirPath) {
        Map<String, String> result = new HashMap<>();
        for (String link : linksTo(dirPath)) {
            result.put(link, dirPath);
        }
        String from = dirPath + "/";
        // '0' is the character after '/'
        for (Map.Entry<String, Set<String>> e : _byTarget.subMap(from, true, dirPath + "0", false).entrySet()) {
            for (String link : e.getValue()) {
                result.put(link, e.getKey());
            }
        }
        return result;
    }

    public int size() {
        return _byLink.size();
    }
}
