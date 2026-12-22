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

import org.drftpd.rulescheck.master.rules.NameCheck.Outcome;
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
    public record Rule(String id, String type, RuleAction action, String message, NameCheck check) {
    }

    /** A rule that failed, or that gave no result */
    public record Finding(Rule rule, String detail) {
    }

    /**
     * @param exempt  the group is in exempt.groups, nothing was checked
     * @param failed  the rules the name breaks, in file order
     * @param unknown the rules that gave no result, in file order. They do not count as failed
     */
    public record NameResult(boolean exempt, List<Finding> failed, List<Finding> unknown) {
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

    public NameResult checkName(String releaseName, RegexBudget regex) {
        ParsedName name = parse(releaseName);
        List<Finding> failed = new ArrayList<>();
        List<Finding> unknown = new ArrayList<>();
        if (name.group() != null && _exemptGroups.contains(name.group().toLowerCase(Locale.ROOT))) {
            return new NameResult(true, failed, unknown);
        }
        for (Rule rule : _rules) {
            Outcome outcome = rule.check().check(name, _anchor, regex);
            switch (outcome.status()) {
                case FAIL -> failed.add(new Finding(rule, outcome.detail()));
                case UNKNOWN -> unknown.add(new Finding(rule, outcome.detail()));
                case PASS -> {
                }
            }
        }
        return new NameResult(false, failed, unknown);
    }
}
