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
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.nuke.NukeUtils;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.conf.DatedSection;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.rulescheck.master.event.RulesCheckEvent;
import org.drftpd.rulescheck.master.metadata.RuleViolation;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.drftpd.rulescheck.master.rules.RegexBudget;
import org.drftpd.rulescheck.master.rules.RegexBudget.NoResultException;
import org.drftpd.rulescheck.master.rules.RuleAction;
import org.drftpd.rulescheck.master.rules.RuleFileException;
import org.drftpd.rulescheck.master.rules.RuleLimits;
import org.drftpd.rulescheck.master.rules.RuleSet;
import org.drftpd.rulescheck.master.rules.RuleSet.Finding;
import org.drftpd.rulescheck.master.rules.RuleSet.NameResult;
import org.drftpd.rulescheck.master.rules.RuleSetLoader;
import org.drftpd.rulescheck.master.rules.RuleSetRegistry;
import org.drftpd.rulescheck.master.rules.RuleSetRegistry.Slot;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Checks releases against the rule sets of the site (RFC 0011). So far only their names, and only to report: nothing
 * is refused or nuked.
 */
public class RulesCheckManager implements PluginInterface {

    private static final Logger logger = LogManager.getLogger(RulesCheckManager.class);

    /** One line per violation and per rule set loaded or rejected, in logs/rulescheck.log */
    private static final Logger audit = LogManager.getLogger("org.drftpd.rulescheck.audit");

    static final String RULES_DIR = "rulescheck/";

    private static final int MAX_DETAIL = 200;

    private volatile RulesCheckSettings _settings = RulesCheckSettings.DISABLED;
    private volatile RuleSetRegistry _registry = RuleSetRegistry.EMPTY;

    /** @return the loaded plugin, null if there is none */
    public static RulesCheckManager getManager() {
        for (PluginInterface plugin : GlobalContext.getGlobalContext().getPlugins()) {
            if (plugin instanceof RulesCheckManager manager) {
                return manager;
            }
        }
        return null;
    }

    @Override
    public void startPlugin() {
        loadConf();
        AnnotationProcessor.process(this);
        logger.debug("Loaded the rules check plugin successfully");
    }

    @Override
    public void stopPlugin(String reason) {
        AnnotationProcessor.unprocess(this);
        logger.debug("Unloaded the rules check plugin successfully");
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Received reload event, reloading");
        loadConf();
    }

    private void loadConf() {
        Properties cfg;
        try {
            cfg = ConfigLoader.loadPluginConfig("rulescheck.conf");
        } catch (RuntimeException e) {
            logger.error("rulescheck.conf cannot be read, the rules check keeps its current settings", e);
            return;
        }
        RulesCheckSettings settings = RulesCheckSettings.read(cfg);
        load(settings, file -> loadRuleFile(file, settings.limits()));
    }

    private static RuleSet loadRuleFile(String name, RuleLimits limits) throws RuleFileException {
        File file;
        try {
            file = ConfigLoader.loadConfigFile(RULES_DIR + name, true);
        } catch (RuntimeException e) {
            throw new RuleFileException(name, 0, "file not found in config/plugins/" + RULES_DIR);
        }
        return RuleSetLoader.load(file.toPath(), file.getName(), limits);
    }

    synchronized void load(RulesCheckSettings settings, RuleSetRegistry.Source source) {
        RuleSetRegistry registry = _registry.reload(settings.files(), source);
        for (Slot slot : registry.getSlots()) {
            RuleSet set = slot.ruleSet();
            if (slot.error() == null) {
                audit.info("LOADED {} set={}/{} rules={}", slot.file(), set.getName(), set.getVersion(),
                        set.getRules().size());
            } else {
                String effect = set == null ? "the rule set is disabled"
                        : "version " + set.getVersion() + " loaded before stays in use";
                logger.warn("Rule set rejected, {}: {}", effect, slot.error().getMessage());
                audit.warn("REJECTED {}: {}", effect, slot.error().getMessage());
            }
        }
        _registry = registry;
        _settings = settings;
    }

    public RulesCheckSettings getSettings() {
        return _settings;
    }

    public List<Slot> getSlots() {
        return _registry.getSlots();
    }

    /** @return the rule set releases in this directory are checked against, null if there is none */
    public RuleSet getRuleSet(String directory) throws NoResultException {
        return _registry.find(directory, new RegexBudget(_settings.limits().regexMillis()));
    }

    /**
     * Checks a name without storing or reporting anything.
     *
     * @param path the path of the release directory, which need not exist
     * @return null if no rule set is bound to the path
     */
    public StageResult checkName(String path) throws NoResultException {
        RulesCheckSettings settings = _settings;
        RuleSet set = getRuleSet(path);
        if (set == null) {
            return null;
        }
        String name = path.substring(path.lastIndexOf('/') + 1);
        NameResult result = set.checkName(name, new RegexBudget(settings.limits().regexMillis()));

        List<RuleViolation> violations = new ArrayList<>();
        for (Finding finding : result.failed()) {
            RuleAction action = finding.rule().action().atMost(settings.maxAction());
            violations.add(new RuleViolation(finding.rule().id(), action.configName(), finding.rule().message(),
                    clean(finding.detail())));
        }
        for (Finding finding : result.unknown()) {
            logger.debug("Rule {} of {}/{} gave no result for {}: {}", finding.rule().id(), set.getName(),
                    set.getVersion(), path, finding.detail());
        }
        String status = result.exempt() ? StageResult.SKIPPED
                : !violations.isEmpty() ? StageResult.FAIL
                : !result.unknown().isEmpty() ? StageResult.UNKNOWN : StageResult.PASS;
        return new StageResult(set.getName(), set.getVersion(), name, System.currentTimeMillis(), status, violations,
                result.unknown().stream().map(f -> f.rule().id()).toList());
    }

    /**
     * Checks the name of a release directory, stores the result on it, and logs and announces what failed.
     *
     * @param username the user whose command started the check
     * @return null if no rule set is bound to the directory
     */
    public StageResult checkAndStore(DirectoryHandle dir, String username) throws FileNotFoundException {
        StageResult result;
        try {
            result = checkName(dir.getPath());
        } catch (NoResultException e) {
            logger.warn("Cannot find the rule set of {}, a binding gave no result: {}", dir.getPath(), e.getMessage());
            return null;
        }
        RulesCheckResult stored;
        try {
            stored = dir.getPluginMetaData(RulesCheckResult.RULESCHECK);
        } catch (KeyNotFoundException e) {
            stored = null;
        }
        if (result == null) {
            if (stored != null) {
                // Moved out of the reach of the rule sets: the old result says nothing about the new place
                dir.removePluginMetaData(RulesCheckResult.RULESCHECK);
            }
            return null;
        }
        dir.addPluginMetaData(RulesCheckResult.RULESCHECK, (stored == null ? new RulesCheckResult() : stored)
                .withStage(RulesCheckResult.STAGE_NAME, result));

        for (RuleViolation violation : result.getViolations()) {
            audit.info("VIOLATION path={} set={}/{} rule={} stage={} action={} user={}: {}{}", clean(dir.getPath()),
                    result.getRuleSet(), result.getVersion(), violation.getRuleId(), RulesCheckResult.STAGE_NAME,
                    violation.getAction(), username, violation.getMessage(),
                    violation.getDetail().isEmpty() ? "" : " (" + violation.getDetail() + ")");
        }
        if (!result.getUnknownRules().isEmpty()) {
            audit.info("NO RESULT path={} set={}/{} stage={} rules={}", clean(dir.getPath()), result.getRuleSet(),
                    result.getVersion(), RulesCheckResult.STAGE_NAME, String.join(",", result.getUnknownRules()));
        }
        if (StageResult.FAIL.equals(result.getStatus())) {
            GlobalContext.getEventService().publishAsync(
                    new RulesCheckEvent(username, dir, RulesCheckResult.STAGE_NAME, result));
        }
        return result;
    }

    /**
     * Same definition as AutoNukeHook: a directory in the root of a section, or in a date directory of a dated one.
     */
    static boolean isRelease(DirectoryHandle dir) {
        if (dir.isRoot() || dir.getParent().isRoot() || dir.getName().startsWith(NukeUtils._nukePrefix)) {
            return false;
        }
        SectionInterface section = GlobalContext.getGlobalContext().getSectionManager().lookup(dir);
        DirectoryHandle parent = dir.getParent();
        return section.getBaseDirectory().equals(section instanceof DatedSection ? parent.getParent() : parent);
    }

    /** Names are chosen by users: no control characters (line breaks, IRC colors) in logs and replies, and not endless */
    static String clean(String text) {
        String cleaned = text.replaceAll("\\p{Cntrl}", "?");
        return cleaned.length() > MAX_DETAIL ? cleaned.substring(0, MAX_DETAIL) + "..." : cleaned;
    }
}
