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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.pre.Pre;
import org.drftpd.master.commands.dir.Dir;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.master.vfs.ObjectNotValidException;
import org.drftpd.rulescheck.master.metadata.RuleViolation;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.drftpd.rulescheck.master.rules.RuleAction;

import java.io.FileNotFoundException;

/**
 * Checks the name of a release when its directory is made, and again when RNTO or SITE PRE gives it another name or
 * place.
 */
public class RulesCheckHooks {

    private static final Logger logger = LogManager.getLogger(RulesCheckHooks.class);

    @CommandHook(commands = "doMKD", priority = 50, type = HookType.POST)
    public void doMKDPostHook(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 257) {
            // MKD failed
            return;
        }
        RulesCheckManager manager = RulesCheckManager.getManager();
        if (manager == null || !manager.getSettings().enabled()) {
            return;
        }
        try {
            check(manager, request.getCurrentDirectory().getDirectoryUnchecked(request.getArgument()), request, response);
        } catch (FileNotFoundException | ObjectNotValidException e) {
            logger.debug("{} is gone, not checked", request.getArgument(), e);
        }
    }

    @CommandHook(commands = "doSITE_PRE", priority = 50, type = HookType.POST)
    public void doSITE_PREPostHook(CommandRequest request, CommandResponse response) {
        DirectoryHandle dir = response.getCode() == 250 ? response.getObject(Pre.PREDIR, null) : null;
        RulesCheckManager manager = RulesCheckManager.getManager();
        if (dir == null || manager == null || !manager.getSettings().enabled()) {
            return;
        }
        try {
            check(manager, dir, request, response);
            manager.recheckFiles(dir, request.getUser());
        } catch (FileNotFoundException e) {
            logger.debug("{} is gone, not checked", dir.getPath(), e);
        }
    }

    @CommandHook(commands = "doRNTO", priority = 50, type = HookType.POST)
    public void doRNTOPostHook(CommandRequest request, CommandResponse response) {
        if (response.getCode() != 250) {
            return;
        }
        InodeHandle renamed = request.getSession().getObject(Dir.RENAMETO, null);
        RulesCheckManager manager = RulesCheckManager.getManager();
        if (renamed == null || manager == null || !manager.getSettings().enabled()) {
            return;
        }
        try {
            if (renamed.isDirectory()) {
                DirectoryHandle dir = new DirectoryHandle(renamed.getPath());
                check(manager, dir, request, response);
                manager.recheckFiles(dir, request.getUser());
            }
        } catch (FileNotFoundException e) {
            logger.debug("{} is gone, not checked", renamed.getPath(), e);
        }
    }

    private static void check(RulesCheckManager manager, DirectoryHandle dir, CommandRequest request,
                              CommandResponse response) throws FileNotFoundException {
        if (!RulesCheckManager.isRelease(dir)) {
            return;
        }
        StageResult result = manager.checkAndStore(dir, request.getUser());
        if (result != null) {
            RulesCheckResult stored = RulesCheckManager.stored(dir);
            addWarnings(stored == null ? result : result.withViolations(stored.getActive(result)), response);
        }
    }

    static void addWarnings(StageResult result, CommandResponse response) {
        for (RuleViolation violation : result.getViolations()) {
            if (!RuleAction.INFO.configName().equals(violation.getAction())) {
                response.addComment("Rules " + result.getRuleSet() + "/" + result.getVersion() + " " + violation);
            }
        }
    }
}
