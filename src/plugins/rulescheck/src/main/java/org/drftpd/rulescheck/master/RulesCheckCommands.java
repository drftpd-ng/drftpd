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

import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.ObjectNotValidException;
import org.drftpd.rulescheck.master.metadata.RuleOverride;
import org.drftpd.rulescheck.master.metadata.RuleViolation;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.drftpd.rulescheck.master.rules.RegexBudget.NoResultException;
import org.drftpd.rulescheck.master.rules.RuleSet;
import org.drftpd.rulescheck.master.rules.RuleSet.Rule;
import org.drftpd.rulescheck.master.rules.RuleSetRegistry.Slot;

import java.io.FileNotFoundException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

/**
 * SITE RULESET shows the rules of a directory, SITE RULESCHECK checks a release or a name.
 */
public class RulesCheckCommands extends CommandInterface {

    /** SITE RULESET [path], SITE RULESET -status */
    public CommandResponse doSITE_RULESET(CommandRequest request) {
        RulesCheckManager manager = RulesCheckManager.getManager();
        if (manager == null) {
            return notLoaded();
        }
        String argument = request.hasArgument() ? request.getArgument().trim() : "";
        if (argument.equalsIgnoreCase("-status")) {
            if (!checkCustomPermission(request, "status.perms", "=siteop")) {
                return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
            }
            return status(manager);
        }
        return rules(manager, resolve(request.getCurrentDirectory(), argument));
    }

    static CommandResponse rules(RulesCheckManager manager, String path) {
        RuleSet set;
        try {
            set = manager.getRuleSet(path);
        } catch (NoResultException e) {
            return noRuleSetFound(e);
        }
        if (set == null) {
            return new CommandResponse(200, "No rule set applies to " + RulesCheckManager.clean(path));
        }
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        response.addComment("Rule set " + set.getName() + ", version " + set.getVersion());
        for (Rule rule : set.getRules()) {
            response.addComment(rule.id() + " [" + rule.action().atMost(manager.getSettings().maxAction()).configName()
                    + "] " + rule.type() + ": " + rule.message());
        }
        addDisabledNote(manager, response);
        return response;
    }

    static CommandResponse status(RulesCheckManager manager) {
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        if (manager.getSlots().isEmpty()) {
            response.addComment("No rule sets in rulescheck.conf");
        }
        for (Slot slot : manager.getSlots()) {
            RuleSet set = slot.ruleSet();
            String text = slot.file() + ": " + (set == null ? "DISABLED"
                    : set.getName() + ", version " + set.getVersion() + ", " + set.getRules().size() + " rules");
            if (slot.error() != null) {
                text += set == null ? "" : ", NEWER FILE REJECTED";
                text += " - " + slot.error().getMessage();
            }
            response.addComment(text);
        }
        addDisabledNote(manager, response);
        return response;
    }

    private static void addDisabledNote(RulesCheckManager manager, CommandResponse response) {
        if (!manager.getSettings().enabled()) {
            response.addComment("The rules check is off (enabled=false in rulescheck.conf)");
        }
    }

    /** SITE RULESCHECK [-n] &lt;dir&gt;, SITE RULESCHECK -name &lt;name&gt; [path] */
    public CommandResponse doSITE_RULESCHECK(CommandRequest request) throws ImproperUsageException {
        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }
        RulesCheckManager manager = RulesCheckManager.getManager();
        if (manager == null) {
            return notLoaded();
        }
        String[] words = request.getArgument().trim().split("\\s+", 2);
        String option = words[0].toLowerCase();
        String rest = words.length > 1 ? words[1] : "";
        if (option.equals("-name")) {
            String[] nameAndPath = rest.split("\\s+", 2);
            if (nameAndPath[0].isEmpty() || nameAndPath[0].indexOf('/') >= 0) {
                throw new ImproperUsageException();
            }
            String parent = resolve(request.getCurrentDirectory(), nameAndPath.length > 1 ? nameAndPath[1] : "");
            return checkOnly(manager, (parent.equals("/") ? "" : parent) + "/" + nameAndPath[0]);
        }
        if (option.equals("-override")) {
            return override(manager, request, rest);
        }
        boolean dryRun = option.equals("-n");
        String argument = dryRun ? rest : request.getArgument().trim();
        if (argument.isEmpty()) {
            throw new ImproperUsageException();
        }
        DirectoryHandle dir;
        try {
            dir = release(request, argument);
        } catch (NoReleaseException e) {
            return new CommandResponse(550, e.getMessage());
        }
        try {
            return report(manager, dir.getPath(), dryRun || !manager.getSettings().enabled() ? manager.checkAll(dir)
                    : manager.checkAllAndStore(dir, request.getUser()));
        } catch (NoResultException e) {
            return noRuleSetFound(e);
        } catch (FileNotFoundException e) {
            return new CommandResponse(550, "No such directory: " + RulesCheckManager.clean(argument));
        }
    }

    private static class NoReleaseException extends Exception {
        NoReleaseException(String message) {
            super(message);
        }
    }

    private static DirectoryHandle release(CommandRequest request, String argument) throws NoReleaseException {
        DirectoryHandle dir;
        try {
            dir = request.getCurrentDirectory().getDirectory(argument, request.getUserObject());
        } catch (FileNotFoundException | ObjectNotValidException | NoSuchUserException | UserFileException e) {
            throw new NoReleaseException("No such directory: " + RulesCheckManager.clean(argument));
        }
        if (!RulesCheckManager.isRelease(dir)) {
            throw new NoReleaseException(RulesCheckManager.clean(dir.getPath()) + " is not a release directory");
        }
        return dir;
    }

    /** SITE RULESCHECK -override &lt;dir&gt; &lt;rule id|all&gt; &lt;reason&gt; */
    private CommandResponse override(RulesCheckManager manager, CommandRequest request, String arguments)
            throws ImproperUsageException {
        if (!checkCustomPermission(request, "override.perms", "=siteop")) {
            return StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
        }
        String[] words = arguments.split("\\s+", 3);
        if (words.length < 3 || words[2].isBlank()) {
            throw new ImproperUsageException();
        }
        try {
            return override(manager, release(request, words[0]), words[1], request.getUser(), words[2]);
        } catch (NoReleaseException e) {
            return new CommandResponse(550, e.getMessage());
        }
    }

    static CommandResponse override(RulesCheckManager manager, DirectoryHandle dir, String ruleId, String username,
                                    String reason) {
        String path = RulesCheckManager.clean(dir.getPath());
        try {
            String id = manager.override(dir, ruleId, username, reason);
            if (id == null) {
                return new CommandResponse(550, "No rule set of " + path + " has the rule "
                        + RulesCheckManager.clean(ruleId) + ", see SITE RULESET " + path);
            }
            return new CommandResponse(200, (id.equals(RuleOverride.ALL) ? "All rules are" : "Rule " + id + " is")
                    + " overridden for " + path);
        } catch (NoResultException e) {
            return noRuleSetFound(e);
        } catch (FileNotFoundException e) {
            return new CommandResponse(550, "No such directory: " + path);
        }
    }

    static CommandResponse checkOnly(RulesCheckManager manager, String path) {
        try {
            StageResult result = manager.checkName(path);
            return report(manager, path, result == null ? Map.of() : Map.of(RulesCheckResult.STAGE_NAME, result));
        } catch (NoResultException e) {
            return noRuleSetFound(e);
        }
    }

    private static CommandResponse noRuleSetFound(NoResultException e) {
        return new CommandResponse(550, "Cannot find the rule set of this directory: " + e.getMessage());
    }

    static CommandResponse report(RulesCheckManager manager, String path, Map<String, StageResult> results) {
        if (results.isEmpty()) {
            return new CommandResponse(200, "No rule set applies to " + RulesCheckManager.clean(path));
        }
        RulesCheckResult found = null;
        try {
            found = RulesCheckManager.stored(new DirectoryHandle(path));
        } catch (FileNotFoundException | ClassCastException e) {
            // only a name to try
        }
        RulesCheckResult stored = found;
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        response.addComment(RulesCheckManager.clean(path));
        results.forEach((stage, result) -> {
            response.addComment("Rule set " + result.getRuleSet() + ", version " + result.getVersion() + ": " + stage
                    + " " + result.getStatus());
            for (RuleViolation violation : result.getViolations()) {
                RuleOverride override = stored == null ? null : stored.getOverride(result, violation);
                response.addComment(violation + (violation.getLimit() == null ? ""
                        : ", weaker than the rule says: " + violation.getLimit())
                        + (override == null ? "" : ", overridden by " + override.getUsername() + ": "
                        + override.getReason()));
            }
            if (!result.getUnknownRules().isEmpty()) {
                response.addComment("No result: " + String.join(", ", result.getUnknownRules()));
            }
        });
        addDisabledNote(manager, response);
        return response;
    }

    private static CommandResponse notLoaded() {
        return new CommandResponse(500, "The rules check plugin is not loaded");
    }

    /** The absolute path of the argument, which need not exist. Without one, the current directory */
    static String resolve(DirectoryHandle current, String argument) {
        Deque<String> parts = new ArrayDeque<>();
        String path = argument.startsWith("/") ? argument : current.getPath() + "/" + argument;
        for (String part : path.split("/")) {
            if (part.equals("..")) {
                parts.pollLast();
            } else if (!part.isEmpty() && !part.equals(".")) {
                parts.addLast(part);
            }
        }
        return "/" + String.join("/", parts);
    }
}
