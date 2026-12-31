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
 * A rule a release breaks, as stored in {@link RulesCheckResult}.
 */
@SuppressWarnings("serial")
public class RuleViolation implements Serializable {

    private String _ruleId;
    private String _action;
    private String _message;
    private String _detail;
    /** Null when the action is the one of the rule; also in results stored before this field existed */
    private String _limit;

    /** For the json reader */
    public RuleViolation() {
    }

    /**
     * @param action  the action taken (info, warn, nuke), after actions.max
     * @param message the text of the rule
     * @param detail  what is wrong in this release
     */
    public RuleViolation(String ruleId, String action, String message, String detail) {
        _ruleId = ruleId;
        _action = action;
        _message = message;
        _detail = detail;
    }

    /**
     * @param limit why the action is weaker than the one of the rule
     * @return a copy with this action
     */
    public RuleViolation limitedTo(String action, String limit) {
        RuleViolation copy = new RuleViolation(_ruleId, action, _message, _detail);
        copy._limit = limit;
        return copy;
    }

    /** @return why the action is weaker than the one of the rule, null if it is not */
    public String getLimit() {
        return _limit;
    }

    public String getRuleId() {
        return _ruleId;
    }

    public String getAction() {
        return _action;
    }

    public String getMessage() {
        return _message;
    }

    public String getDetail() {
        return _detail;
    }

    /** {@code N2 [warn] Resolution tag is required (missing: resolution)} */
    @Override
    public String toString() {
        return _ruleId + " [" + _action + "] " + _message + (_detail.isEmpty() ? "" : " (" + _detail + ")");
    }
}
