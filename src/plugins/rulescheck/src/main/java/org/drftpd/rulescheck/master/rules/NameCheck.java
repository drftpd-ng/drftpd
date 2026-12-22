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

import org.drftpd.rulescheck.master.rules.ParsedName.Tag;
import org.drftpd.rulescheck.master.rules.RegexBudget.NoResultException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The name.* check types.
 */
public interface NameCheck {

    enum Status {PASS, FAIL, UNKNOWN}

    /** @param detail what is wrong in this name, or why there is no result; empty for PASS */
    record Outcome(Status status, String detail) {
        static final Outcome PASS = new Outcome(Status.PASS, "");

        static Outcome fail(String detail) {
            return new Outcome(Status.FAIL, detail);
        }

        static Outcome unknown(String detail) {
            return new Outcome(Status.UNKNOWN, detail);
        }
    }

    Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex);

    private static Outcome noAnchor(ParsedName.Anchor anchor, boolean fail) {
        String detail = "no " + anchor.description() + " in the name";
        return fail ? Outcome.fail(detail) : Outcome.unknown(detail);
    }

    /** name.required: each class occurs at least once. The one check that fails when the anchor is missing */
    record Required(List<String> classes) implements NameCheck {
        @Override
        public Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex) {
            if (!name.anchorFound()) {
                return noAnchor(anchor, true);
            }
            Set<String> missing = new LinkedHashSet<>(classes);
            name.tags().forEach(tag -> missing.remove(tag.wordClass()));
            return missing.isEmpty() ? Outcome.PASS : Outcome.fail("missing: " + String.join(", ", missing));
        }
    }

    /** name.unique: each class occurs at most once */
    record Unique(List<String> classes) implements NameCheck {
        @Override
        public Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex) {
            if (!name.anchorFound()) {
                return noAnchor(anchor, false);
            }
            Map<String, List<String>> found = new LinkedHashMap<>();
            for (Tag tag : name.tags()) {
                if (tag.wordClass() != null && classes.contains(tag.wordClass())) {
                    found.computeIfAbsent(tag.wordClass(), c -> new ArrayList<>()).add(tag.text());
                }
            }
            String repeated = found.entrySet().stream().filter(e -> e.getValue().size() > 1)
                    .map(e -> e.getKey() + " (" + String.join(" ", e.getValue()) + ")")
                    .collect(Collectors.joining(", "));
            return repeated.isEmpty() ? Outcome.PASS : Outcome.fail("more than one " + repeated);
        }
    }

    /** name.order: the classes that are present appear in this order */
    record Order(List<String> classes) implements NameCheck {
        @Override
        public Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex) {
            if (!name.anchorFound()) {
                return noAnchor(anchor, false);
            }
            Tag last = null;
            for (Tag tag : name.tags()) {
                if (tag.wordClass() == null || !classes.contains(tag.wordClass())) {
                    continue;
                }
                if (last != null && classes.indexOf(tag.wordClass()) < classes.indexOf(last.wordClass())) {
                    return Outcome.fail(tag.wordClass() + " (" + tag.text() + ") must come before "
                            + last.wordClass() + " (" + last.text() + ")");
                }
                last = tag;
            }
            return Outcome.PASS;
        }
    }

    /** name.unknown: every token after the anchor is in a vocabulary or in the allowed words (lower case) */
    record Unknown(Set<String> allow) implements NameCheck {
        @Override
        public Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex) {
            if (!name.anchorFound()) {
                return noAnchor(anchor, false);
            }
            String unknown = name.tags().stream()
                    .filter(tag -> tag.wordClass() == null && !allow.contains(tag.text().toLowerCase(Locale.ROOT)))
                    .map(Tag::text).collect(Collectors.joining(", "));
            return unknown.isEmpty() ? Outcome.PASS : Outcome.fail("unknown: " + unknown);
        }
    }

    /** name.charset: only these characters are used */
    record Charset(List<Range> allowed) implements NameCheck {

        record Range(int from, int to) {
        }

        @Override
        public Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex) {
            Set<Integer> bad = name.name().codePoints()
                    .filter(c -> allowed.stream().noneMatch(r -> c >= r.from() && c <= r.to()))
                    .boxed().collect(Collectors.toCollection(TreeSet::new));
            return bad.isEmpty() ? Outcome.PASS : Outcome.fail("not allowed: " + bad.stream()
                    .map(c -> c == ' ' ? "space" : Character.toString(c)).collect(Collectors.joining(" ")));
        }
    }

    /** name.length: length bounds, in characters */
    record Length(int min, int max) implements NameCheck {
        @Override
        public Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex) {
            int length = name.name().codePointCount(0, name.name().length());
            if (length < min) {
                return Outcome.fail(length + " characters, at least " + min + " expected");
            }
            return length > max ? Outcome.fail(length + " characters, at most " + max + " allowed") : Outcome.PASS;
        }
    }

    /** name.group: there is a group, and the pattern (may be null) is found in it */
    record Group(Pattern pattern) implements NameCheck {
        @Override
        public Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex) {
            if (name.group() == null) {
                return Outcome.fail("no -GROUP at the end");
            }
            try {
                return pattern == null || regex.find(pattern, name.group())
                        ? Outcome.PASS : Outcome.fail("group: " + name.group());
            } catch (NoResultException e) {
                return Outcome.unknown(e.getMessage());
            }
        }
    }

    /** name.regex: the pattern is found in the name (mode=match), or is not (mode=reject) */
    record Regex(Pattern pattern, boolean reject) implements NameCheck {
        @Override
        public Outcome check(ParsedName name, ParsedName.Anchor anchor, RegexBudget regex) {
            try {
                if (regex.find(pattern, name.name()) != reject) {
                    return Outcome.PASS;
                }
                return Outcome.fail(reject ? "matches a rejected pattern" : "does not match the required pattern");
            } catch (NoResultException e) {
                return Outcome.unknown(e.getMessage());
            }
        }
    }
}
