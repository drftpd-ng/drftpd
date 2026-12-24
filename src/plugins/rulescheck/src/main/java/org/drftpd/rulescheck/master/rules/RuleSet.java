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

import org.drftpd.mediainfo.common.MediaInfo;
import org.drftpd.rulescheck.master.rules.Check.Outcome;
import org.drftpd.rulescheck.master.rules.ParsedName.Anchor;
import org.drftpd.rulescheck.master.rules.RegexBudget.NoResultException;

import java.time.Year;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A valid rule file, made by {@link RuleSetLoader}. Immutable.
 */
public final class RuleSet {

    /**
     * @param id      short name of the rule, unique in the set
     * @param type    the check type, e.g. name.required
     * @param action  what to do when it fails
     * @param message text for users
     */
    public record Rule(String id, String type, RuleAction action, String message, Check check) {
    }

    /** A rule that failed, or that gave no result */
    public record Finding(Rule rule, String detail) {
    }

    /**
     * @param exempt  the group is in exempt.groups, nothing was checked
     * @param failed  the rules the release breaks, in file order
     * @param unknown the rules that gave no result, in file order. They do not count as failed
     */
    public record Findings(boolean exempt, List<Finding> failed, List<Finding> unknown) {
    }

    private final String _name;
    private final String _version;
    private final List<Pattern> _bindings;
    private final Anchor _anchor;
    private final Set<String> _exemptGroups;
    private final Vocabulary _vocabulary;
    private final List<Rule> _rules;

    RuleSet(String name, String version, List<Pattern> bindings, Anchor anchor, Set<String> exemptGroups,
            Vocabulary vocabulary, List<Rule> rules) {
        _name = name;
        _version = version;
        _bindings = List.copyOf(bindings);
        _anchor = anchor;
        _exemptGroups = Set.copyOf(exemptGroups);
        _vocabulary = vocabulary;
        _rules = List.copyOf(rules);
    }

    public String getName() {
        return _name;
    }

    public String getVersion() {
        return _version;
    }

    public List<Rule> getRules() {
        return _rules;
    }

    /**
     * @param directory the path of a directory. As in perms.conf the globs see it with a '/' at the end
     * @throws NoResultException if a glob could not be evaluated in time
     */
    boolean isBoundTo(String directory, RegexBudget regex) throws NoResultException {
        String path = directory.endsWith("/") ? directory : directory + "/";
        for (Pattern binding : _bindings) {
            if (regex.matches(binding, path)) {
                return true;
            }
        }
        return false;
    }

    ParsedName parse(String releaseName) {
        return NameParser.parse(releaseName, _anchor, _vocabulary, Year.now().getValue() + 1);
    }

    /** @return whether the set has rules of this kind */
    public boolean has(Class<? extends Check> kind) {
        return _rules.stream().anyMatch(rule -> kind.isInstance(rule.check()));
    }

    /** Runs the name.* rules */
    public Findings checkName(String releaseName, RegexBudget regex) {
        ParsedName name = parse(releaseName);
        return check(name, NameCheck.class, check -> check.check(name, _anchor, regex));
    }

    /** Runs the pack.* rules */
    public Findings checkPack(String releaseName, ReleaseFiles files, RegexBudget regex) {
        return check(parse(releaseName), PackCheck.class, check -> files.uncertain() != null
                ? Outcome.unknown(files.uncertain()) : check.check(files.root(), regex));
    }

    /**
     * Runs the media.* rules
     *
     * @param files what mediainfo found in the media files of the release
     */
    public Findings checkMedia(String releaseName, List<MediaInfo> files, RegexBudget regex) {
        ParsedName name = parse(releaseName);
        return check(name, MediaCheck.class, check -> check.checkAll(name, files));
    }

    private interface Runner<C extends Check> {
        Outcome run(C check) throws NoResultException;
    }

    private <C extends Check> Findings check(ParsedName name, Class<C> kind, Runner<C> runner) {
        List<Finding> failed = new ArrayList<>();
        List<Finding> unknown = new ArrayList<>();
        if (name.group() != null && _exemptGroups.contains(name.group().toLowerCase(Locale.ROOT))) {
            return new Findings(true, failed, unknown);
        }
        for (Rule rule : _rules) {
            if (!kind.isInstance(rule.check())) {
                continue;
            }
            Outcome outcome;
            try {
                outcome = runner.run(kind.cast(rule.check()));
            } catch (NoResultException e) {
                outcome = Outcome.unknown(e.getMessage());
            }
            switch (outcome.status()) {
                case FAIL -> failed.add(new Finding(rule, outcome.detail()));
                case UNKNOWN -> unknown.add(new Finding(rule, outcome.detail()));
                case PASS -> {
                }
            }
        }
        return new Findings(false, failed, unknown);
    }
}
