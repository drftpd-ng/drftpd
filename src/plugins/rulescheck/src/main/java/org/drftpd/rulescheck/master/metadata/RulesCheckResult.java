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
import java.util.Collections;
import java.util.LinkedHashMap;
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

    /**
     * @param result null to remove the stage
     * @return a copy with the result of this stage replaced
     */
    public RulesCheckResult withStage(String stage, StageResult result) {
        RulesCheckResult copy = new RulesCheckResult();
        copy._stages.putAll(_stages);
        if (result == null) {
            copy._stages.remove(stage);
        } else {
            copy._stages.put(stage, result);
        }
        return copy;
    }
}
