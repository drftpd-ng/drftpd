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
package org.drftpd.rulescheck.master.metadata;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The result of one stage of the rules check, as stored in {@link RulesCheckResult}.
 */
@SuppressWarnings("serial")
public class StageResult implements Serializable {

    /** No rule failed */
    public static final String PASS = "pass";
    /** At least one rule failed */
    public static final String FAIL = "fail";
    /** No rule failed, but at least one gave no result */
    public static final String UNKNOWN = "unknown";
    /** Files can still be added, the final result follows. Never acted on */
    public static final String PROVISIONAL = "provisional";
    /** Nothing was checked, the group is exempt */
    public static final String SKIPPED = "skipped";

    private String _ruleSet;
    private String _version;
    private String _checkedName;
    private long _time;
    private String _status;
    private ArrayList<RuleViolation> _violations = new ArrayList<>();
    private ArrayList<String> _unknownRules = new ArrayList<>();

    /** For the json reader */
    public StageResult() {
    }

    /**
     * @param checkedName  the release name the check ran on
     * @param unknownRules ids of the rules that gave no result
     */
    public StageResult(String ruleSet, String version, String checkedName, long time, String status,
                       List<RuleViolation> violations, List<String> unknownRules) {
        _ruleSet = ruleSet;
        _version = version;
        _checkedName = checkedName;
        _time = time;
        _status = status;
        _violations = new ArrayList<>(violations);
        _unknownRules = new ArrayList<>(unknownRules);
    }

    /** @return a copy with this status */
    public StageResult withStatus(String status) {
        return new StageResult(_ruleSet, _version, _checkedName, _time, status, _violations, _unknownRules);
    }

    /** @return a copy with these violations */
    public StageResult withViolations(List<RuleViolation> violations) {
        return new StageResult(_ruleSet, _version, _checkedName, _time, _status, violations, _unknownRules);
    }

    /** @return whether the other result says the same, whenever it was made */
    public boolean sameAs(StageResult other) {
        return other != null && _ruleSet.equals(other._ruleSet) && _version.equals(other._version)
                && _status.equals(other._status) && _unknownRules.equals(other._unknownRules)
                && _violations.stream().map(Object::toString).toList()
                .equals(other._violations.stream().map(Object::toString).toList());
    }

    public String getRuleSet() {
        return _ruleSet;
    }

    public String getVersion() {
        return _version;
    }

    public String getCheckedName() {
        return _checkedName;
    }

    public long getTime() {
        return _time;
    }

    public String getStatus() {
        return _status;
    }

    public List<RuleViolation> getViolations() {
        return Collections.unmodifiableList(_violations);
    }

    public List<String> getUnknownRules() {
        return Collections.unmodifiableList(_unknownRules);
    }
}
