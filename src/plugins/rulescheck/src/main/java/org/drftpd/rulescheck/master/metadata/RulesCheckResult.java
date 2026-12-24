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

import org.drftpd.common.dynamicdata.Key;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The results of the rules check of a release, stored on its directory.
 */
@SuppressWarnings("serial")
public class RulesCheckResult implements Serializable {

    public static final Key<RulesCheckResult> RULESCHECK = new Key<>(RulesCheckResult.class, "rulescheck");

    public static final String STAGE_NAME = "name";
    public static final String STAGE_PACK = "pack";
    public static final String STAGE_MEDIA = "media";

    private LinkedHashMap<String, StageResult> _stages = new LinkedHashMap<>();
    /** Null in results stored before this field existed */
    private ArrayList<RuleOverride> _overrides = new ArrayList<>();

    /** Also used by the json reader */
    public RulesCheckResult() {
    }

    /** @return the result of the stage, null if it did not run */
    public StageResult getStage(String stage) {
        return _stages.get(stage);
    }

    /** @return the results by stage */
    public Map<String, StageResult> getStages() {
        return Collections.unmodifiableMap(_stages);
    }

    public List<RuleOverride> getOverrides() {
        return _overrides == null ? List.of() : Collections.unmodifiableList(_overrides);
    }

    /** @return a copy with this override added, in place of one for the same rule */
    public RulesCheckResult withOverride(RuleOverride override) {
        RulesCheckResult copy = new RulesCheckResult();
        copy._stages.putAll(_stages);
        getOverrides().stream().filter(o -> !o.isForSameRule(override))
                .forEach(copy._overrides::add);
        copy._overrides.add(override);
        return copy;
    }

    /** @return the override that sets this violation aside, null if there is none */
    public RuleOverride getOverride(StageResult stage, RuleViolation violation) {
        return getOverrides().stream().filter(o -> o.isFor(stage.getRuleSet(), stage.getVersion())
                && o.covers(violation.getRuleId())).findFirst().orElse(null);
    }

    /** @return the violations of the stage that are not overridden */
    public List<RuleViolation> getActive(StageResult stage) {
        return stage.getViolations().stream().filter(v -> getOverride(stage, v) == null).toList();
    }

    /**
     * @param result null to remove the stage
     * @param forget whether overrides for another version of this rule set are removed. Those for other rule sets stay:
     *               the release can come back
     * @return a copy with the result of this stage replaced
     */
    public RulesCheckResult withStage(String stage, StageResult result, boolean forget) {
        RulesCheckResult copy = new RulesCheckResult();
        copy._stages.putAll(_stages);
        for (RuleOverride override : getOverrides()) {
            if (!forget || result == null || !override.isOutdated(result.getRuleSet(), result.getVersion())) {
                copy._overrides.add(override);
            }
        }
        if (result == null) {
            copy._stages.remove(stage);
        } else {
            copy._stages.put(stage, result);
        }
        return copy;
    }

    /** As {@link #withStage(String, StageResult, boolean)}, outdated overrides are removed */
    public RulesCheckResult withStage(String stage, StageResult result) {
        return withStage(stage, result, true);
    }

    /** @return a copy with the overrides only */
    public RulesCheckResult withoutStages() {
        RulesCheckResult copy = new RulesCheckResult();
        copy._overrides.addAll(getOverrides());
        return copy;
    }
}
