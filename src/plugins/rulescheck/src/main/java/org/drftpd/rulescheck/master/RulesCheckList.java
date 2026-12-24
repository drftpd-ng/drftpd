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
package org.drftpd.rulescheck.master;

import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.slave.LightRemoteInode;
import org.drftpd.master.commands.list.AddListElementsInterface;
import org.drftpd.master.commands.list.ListElementsContainer;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.rulescheck.master.metadata.RuleViolation;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;

import java.io.FileNotFoundException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The status entry in the listing of a checked release (bar.enabled in rulescheck.conf).
 */
public class RulesCheckList implements AddListElementsInterface {

    static final String KEY = "rulescheck.bar";

    @Override
    public void initialize() {
        // the settings are read by RulesCheckManager
    }

    @Override
    public void unload() {
        // nothing to release
    }

    @Override
    public ListElementsContainer addElements(DirectoryHandle dir, ListElementsContainer container) {
        RulesCheckManager manager = RulesCheckManager.getManager();
        if (manager == null || !manager.getSettings().enabled() || !manager.getSettings().barEnabled()) {
            return container;
        }
        try {
            RulesCheckResult result = dir.getPluginMetaData(RulesCheckResult.RULESCHECK);
            Map<String, Object> env = variables(result);
            if (env != null) {
                String name = container.getSession().jprintf(container.getCommandManager().getResourceBundle(), KEY,
                        env, container.getUser());
                container.getElements().add(new LightRemoteInode(name, "drftpd", "drftpd",
                        manager.getSettings().barDirectory(), dir.lastModified(), 0L));
            }
        } catch (KeyNotFoundException | FileNotFoundException e) {
            // not checked, or deleted during the listing
        }
        return container;
    }

    /** @return the variables of the theme, null if there is nothing to show */
    static Map<String, Object> variables(RulesCheckResult result) {
        StageResult any = result.getStages().values().stream().findFirst().orElse(null);
        if (any == null) {
            return null;
        }
        Map<String, Object> env = new HashMap<>();
        env.put("ruleset", any.getRuleSet());
        env.put("version", any.getVersion());
        env.put("status", status(result));
        return env;
    }

    /** {@code 2 warn, 1 info}, or the state of the stages when no rule failed */
    static String status(RulesCheckResult result) {
        Map<String, Integer> actions = new LinkedHashMap<>();
        for (StageResult stage : result.getStages().values()) {
            if (StageResult.PROVISIONAL.equals(stage.getStatus())) {
                // what fails now may still be uploaded
                continue;
            }
            for (RuleViolation violation : result.getActive(stage)) {
                actions.merge(violation.getAction(), 1, Integer::sum);
            }
        }
        if (!actions.isEmpty()) {
            return actions.entrySet().stream().map(e -> e.getValue() + " " + e.getKey())
                    .collect(Collectors.joining(", "));
        }
        for (String status : new String[]{StageResult.PROVISIONAL, StageResult.UNKNOWN, StageResult.SKIPPED}) {
            if (result.getStages().values().stream().anyMatch(s -> status.equals(s.getStatus()))) {
                return status;
            }
        }
        return result.getStages().values().stream().anyMatch(s -> !s.getViolations().isEmpty()) ? "overridden"
                : StageResult.PASS;
    }
}
