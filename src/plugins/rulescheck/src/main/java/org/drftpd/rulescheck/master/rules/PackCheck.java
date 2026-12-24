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
package org.drftpd.rulescheck.master.rules;

import org.drftpd.rulescheck.master.rules.RegexBudget.NoResultException;
import org.drftpd.rulescheck.master.rules.ReleaseFiles.Entry;
import org.drftpd.rulescheck.master.rules.ReleaseFiles.Folder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The pack.* check types. File and directory names are compared without case.
 */
public non-sealed interface PackCheck extends Check {

    /** Most names listed in one detail */
    int MAX_NAMES = 5;

    Outcome check(Folder release, RegexBudget regex) throws NoResultException;

    private static Outcome count(int count, int min, int max, String what) {
        String found = count + " " + what;
        if (count < min) {
            return Outcome.fail(found + ", at least " + min + " expected");
        }
        return count > max ? Outcome.fail(found + ", at most " + max + " allowed") : Outcome.PASS;
    }

    private static int matching(Folder folder, Globs globs, RegexBudget regex) throws NoResultException {
        int count = 0;
        for (Entry file : folder.files()) {
            if (globs.match(file.name(), regex)) {
                count++;
            }
        }
        return count;
    }

    /** @param hidden how many more there are whose names are not shown */
    private static Outcome found(String what, List<String> names, int hidden) {
        if (names.isEmpty() && hidden == 0) {
            return Outcome.PASS;
        }
        String text = names.stream().limit(MAX_NAMES).collect(Collectors.joining(", "))
                + (names.size() > MAX_NAMES ? " +" + (names.size() - MAX_NAMES) + " more" : "");
        return Outcome.fail(what + text + (hidden == 0 ? "" : (text.isEmpty() ? "" : ", ") + hidden + " hidden"));
    }

    /** pack.count: number of files in the release directory itself, without its subdirectories */
    record Count(Globs globs, int min, int max) implements PackCheck {
        @Override
        public Outcome check(Folder release, RegexBudget regex) throws NoResultException {
            return count(matching(release, globs, regex), min, max, globs.text());
        }
    }

    /** pack.subdir.count: number of files in the subdirectories with this name; a missing one has 0 files */
    record SubdirCount(Globs subdir, Globs globs, int min, int max) implements PackCheck {
        @Override
        public Outcome check(Folder release, RegexBudget regex) throws NoResultException {
            int count = 0;
            for (Folder folder : release.folders()) {
                if (subdir.match(folder.name(), regex)) {
                    count += matching(folder, globs, regex);
                }
            }
            return count(count, min, max, globs.text() + " in " + subdir.text());
        }
    }

    /** pack.forbidden: no such file anywhere in the release */
    record Forbidden(Globs globs) implements PackCheck {
        @Override
        public Outcome check(Folder release, RegexBudget regex) throws NoResultException {
            List<String> found = new ArrayList<>();
            int hidden = collect(release, regex, found);
            return found("found: ", found, hidden);
        }

        /** @return the number of hidden files */
        private int collect(Folder folder, RegexBudget regex, List<String> found) throws NoResultException {
            int hidden = 0;
            for (Entry file : folder.files()) {
                if (!globs.match(file.name(), regex)) {
                    continue;
                }
                if (file.hidden()) {
                    hidden++;
                } else {
                    found.add(folder.path().isEmpty() ? file.name() : folder.path() + "/" + file.name());
                }
            }
            for (Folder sub : folder.folders()) {
                hidden += collect(sub, regex, found);
            }
            return hidden;
        }
    }

    /** pack.subdirs: the release directory has no other subdirectories than these */
    record Subdirs(Globs allowed) implements PackCheck {
        @Override
        public Outcome check(Folder release, RegexBudget regex) throws NoResultException {
            List<String> others = new ArrayList<>();
            int hidden = 0;
            for (Folder folder : release.folders()) {
                if (allowed.match(folder.name(), regex)) {
                    continue;
                }
                if (folder.hidden()) {
                    hidden++;
                } else {
                    others.add(folder.name());
                }
            }
            return found("not allowed: ", others, hidden);
        }
    }

    /**
     * pack.archive: in each archive set, every volume but the last has the same size, one of the allowed ones, and the
     * last is not larger. A set is the volumes with the same base name in one directory. No volumes at all is a pass:
     * pack.count tells whether there must be some.
     *
     * @param sizes      allowed volume sizes in bytes, empty for any
     * @param maxVolumes most volumes in one set
     */
    record Archive(Globs globs, List<Long> sizes, int maxVolumes) implements PackCheck {

        private static final Pattern PART = Pattern.compile("(.+)\\.part(\\d{1,5})\\.rar");
        private static final Pattern RAR = Pattern.compile("(.+)\\.rar");
        private static final Pattern OLD_STYLE = Pattern.compile("(.+)\\.([r-z])(\\d\\d)");
        private static final Pattern NUMBERED = Pattern.compile("(.+)\\.(\\d{3})");

        /** @param set the base name and the kind of volume, @param order the place in the set */
        private record Volume(String set, int order, Entry file) {
        }

        @Override
        public Outcome check(Folder release, RegexBudget regex) throws NoResultException {
            Map<String, List<Volume>> sets = new TreeMap<>();
            collect(release, regex, sets);
            for (List<Volume> set : sets.values()) {
                set.sort(Comparator.comparingInt(Volume::order).thenComparing(v -> v.file().name()));
                Outcome outcome = checkSet(set.stream().map(Volume::file).toList());
                if (outcome.status() != Status.PASS) {
                    return outcome;
                }
            }
            return Outcome.PASS;
        }

        private void collect(Folder folder, RegexBudget regex, Map<String, List<Volume>> sets)
                throws NoResultException {
            for (Entry file : folder.files()) {
                if (globs.match(file.name(), regex)) {
                    Volume volume = volume(file);
                    sets.computeIfAbsent(folder.path() + "/" + volume.set(), k -> new ArrayList<>()).add(volume);
                }
            }
            for (Folder sub : folder.folders()) {
                collect(sub, regex, sets);
            }
        }

        private static Volume volume(Entry file) {
            String name = file.name().toLowerCase(Locale.ROOT);
            Matcher m = PART.matcher(name);
            if (m.matches()) {
                return new Volume(m.group(1) + ".part", Integer.parseInt(m.group(2)), file);
            }
            m = RAR.matcher(name);
            if (m.matches()) {
                return new Volume(m.group(1) + ".rar", -1, file);
            }
            m = OLD_STYLE.matcher(name);
            if (m.matches()) {
                return new Volume(m.group(1) + ".rar", (m.group(2).charAt(0) - 'r') * 100
                        + Integer.parseInt(m.group(3)), file);
            }
            m = NUMBERED.matcher(name);
            if (m.matches()) {
                return new Volume(m.group(1) + ".001", Integer.parseInt(m.group(2)), file);
            }
            // Not a volume of a set (zip, 7z...): an archive of its own
            return new Volume(name, 0, file);
        }

        private Outcome checkSet(List<Entry> volumes) {
            Entry first = volumes.getFirst();
            Entry last = volumes.getLast();
            if (volumes.size() > maxVolumes) {
                return Outcome.fail(first.shownName() + " has " + volumes.size() + " volumes, at most " + maxVolumes
                        + " allowed");
            }
            if (volumes.size() == 1) {
                return !sizes.isEmpty() && sizes.stream().noneMatch(size -> first.size() <= size)
                        ? Outcome.fail(first.shownName() + " has " + first.size() + " bytes, larger than allowed")
                        : Outcome.PASS;
            }
            for (Entry volume : volumes.subList(0, volumes.size() - 1)) {
                if (volume.size() != first.size()) {
                    return Outcome.fail("sizes differ: " + first.shownName() + " has " + first.size() + " bytes, "
                            + volume.shownName() + " has " + volume.size());
                }
            }
            if (!sizes.isEmpty() && !sizes.contains(first.size())) {
                return Outcome.fail("volumes of " + first.size() + " bytes are not allowed (" + first.shownName() + ")");
            }
            return last.size() <= first.size() ? Outcome.PASS
                    : Outcome.fail("the last volume " + last.shownName() + " is larger than the others");
        }
    }
}
