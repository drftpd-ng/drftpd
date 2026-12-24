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

/**
 * A rule a siteop has set aside for one release, as stored in {@link RulesCheckResult}. It holds for one version of a
 * rule set.
 */
@SuppressWarnings("serial")
public class RuleOverride implements Serializable {

    /** Instead of a rule id: every rule */
    public static final String ALL = "all";

    private String _ruleSet;
    private String _version;
    private String _ruleId;
    private String _username;
    private long _time;
    private String _reason;

    /** For the json reader */
    public RuleOverride() {
    }

    public RuleOverride(String ruleSet, String version, String ruleId, String username, long time, String reason) {
        _ruleSet = ruleSet;
        _version = version;
        _ruleId = ruleId;
        _username = username;
        _time = time;
        _reason = reason;
    }

    boolean isFor(String ruleSet, String version) {
        return _ruleSet.equals(ruleSet) && _version.equals(version);
    }

    /** @return whether it was made for another version of this rule set. One for another rule set is not */
    boolean isOutdated(String ruleSet, String version) {
        return _ruleSet.equals(ruleSet) && !_version.equals(version);
    }

    boolean isForSameRule(RuleOverride other) {
        return _ruleSet.equals(other._ruleSet) && _ruleId.equalsIgnoreCase(other._ruleId);
    }

    boolean covers(String ruleId) {
        return _ruleId.equals(ALL) || _ruleId.equalsIgnoreCase(ruleId);
    }

    public String getRuleId() {
        return _ruleId;
    }

    public String getUsername() {
        return _username;
    }

    public long getTime() {
        return _time;
    }

    public String getReason() {
        return _reason;
    }
}
