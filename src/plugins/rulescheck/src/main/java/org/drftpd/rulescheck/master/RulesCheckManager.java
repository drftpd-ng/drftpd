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
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.nuke.NukeUtils;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.event.TransferEvent;
import org.drftpd.master.permissions.PathPermission;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.conf.DatedSection;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.master.vfs.event.VirtualFileSystemRenameEvent;
import org.drftpd.rulescheck.master.event.RulesCheckEvent;
import org.drftpd.rulescheck.master.metadata.RuleViolation;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.drftpd.rulescheck.master.rules.Check;
import org.drftpd.rulescheck.master.rules.MediaCheck;
import org.drftpd.rulescheck.master.rules.MediaFiles;
import org.drftpd.rulescheck.master.rules.MediaInfoPlugin;
import org.drftpd.rulescheck.master.rules.NameCheck;
import org.drftpd.rulescheck.master.rules.PackCheck;
import org.drftpd.rulescheck.master.rules.RegexBudget;
import org.drftpd.rulescheck.master.rules.RegexBudget.NoResultException;
import org.drftpd.rulescheck.master.rules.ReleaseFiles;
import org.drftpd.rulescheck.master.rules.RuleAction;
import org.drftpd.rulescheck.master.rules.RuleFileException;
import org.drftpd.rulescheck.master.rules.RuleLimits;
import org.drftpd.rulescheck.master.rules.RuleSet;
import org.drftpd.rulescheck.master.rules.RuleSet.Finding;
import org.drftpd.rulescheck.master.rules.RuleSet.Findings;
import org.drftpd.rulescheck.master.rules.RuleSetLoader;
import org.drftpd.rulescheck.master.rules.RuleSetRegistry;
import org.drftpd.rulescheck.master.rules.RuleSetRegistry.Slot;
import org.drftpd.zipscript.master.sfv.event.SFVMemberTransferEvent;
import org.drftpd.zipscript.master.zip.event.ZipTransferEvent;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks releases against the rule sets of the site (RFC 0011), only to report: nothing is refused or nuked.
 * <ul>
 * <li>The name is checked by {@link RulesCheckHooks}, in the command that makes or moves the directory.</li>
 * <li>The packaging is checked when the race is complete, on a thread of this plugin. That result is provisional,
 * because the NFO and the sample often come last: the final one follows pack.settle minutes later.</li>
 * <li>The media data is checked when the mediainfo plugin has read a file. This plugin never runs mediainfo.</li>
 * </ul>
 */
public class RulesCheckManager implements PluginInterface {

    private static final Logger logger = LogManager.getLogger(RulesCheckManager.class);

    /** One line per violation and per rule set loaded or rejected, in logs/rulescheck.log */
    private static final Logger audit = LogManager.getLogger("org.drftpd.rulescheck.audit");

    static final String RULES_DIR = "rulescheck/";

    private static final int MAX_DETAIL = 200;

    private volatile RulesCheckSettings _settings = RulesCheckSettings.DISABLED;
    private volatile RuleSetRegistry _registry = RuleSetRegistry.EMPTY;

    /** How often a release whose files cannot be judged (slave offline...) is tried again */
    static final int MAX_RETRIES = 12;

    private static final int TICK_SECONDS = 30;

    /** Directories looked at to find the release a file belongs to */
    private static final int MAX_LEVELS = 4;

    private final SettleQueue _queue;

    /** Results are read, changed and written back: one at a time */
    private final Object _storeLock = new Object();

    private volatile ScheduledThreadPoolExecutor _executor;

    /** Null without the mediainfo plugin. Its class cannot be loaded then, so it is not named here */
    private Object _mediaListener;

    /** Checks submitted and not started. The queue of the executor also has the timer */
    private final AtomicInteger _waiting = new AtomicInteger();

    public RulesCheckManager() {
        this(Path.of("userdata", "rulescheck.json"));
    }

    RulesCheckManager(Path stateFile) {
        _queue = new SettleQueue(stateFile);
    }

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
        _queue.load();
        startTimer();
        AnnotationProcessor.process(this);
        if (MediaInfoPlugin.isPresent()) {
            _mediaListener = new MediaInfoListener(this);
            AnnotationProcessor.process(_mediaListener);
        } else {
            logger.info("The mediainfo plugin is not there: rule files with media.* rules are rejected");
        }
        logger.debug("Loaded the rules check plugin successfully");
    }

    void startTimer() {
        _waiting.set(0);
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "RulesCheck");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(guarded(() -> settleDue(System.currentTimeMillis())), TICK_SECONDS,
                TICK_SECONDS, TimeUnit.SECONDS);
        _executor = executor;
    }

    void stopTimer() {
        ScheduledThreadPoolExecutor executor = _executor;
        _executor = null;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Override
    public void stopPlugin(String reason) {
        AnnotationProcessor.unprocess(this);
        if (_mediaListener != null) {
            AnnotationProcessor.unprocess(_mediaListener);
            _mediaListener = null;
        }
        stopTimer();
        _queue.save();
        logger.debug("Unloaded the rules check plugin successfully");
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Received reload event, reloading");
        loadConf();
    }

    @EventSubscriber
    public void onSFVMemberTransferEvent(SFVMemberTransferEvent event) {
        if (event.getSFVStatus().isFinished()) {
            onComplete(event);
        }
    }

    @EventSubscriber
    public void onZipTransferEvent(ZipTransferEvent event) {
        if (event.getDizInfo().isValid() && event.getDizStatus().isFinished()) {
            onComplete(event);
        }
    }

    /** The mediainfo plugin has read a file in this directory */
    void onMediaRead(DirectoryHandle dir) {
        if (_settings.enabled()) {
            submit(dir, () -> mediaRead(dir));
        }
    }

    private void onComplete(TransferEvent event) {
        if (_settings.enabled()) {
            DirectoryHandle dir = event.getTransferFile().getParent();
            String username = event.getUser() == null ? "" : event.getUser().getName();
            submit(dir, () -> completed(dir, username));
        }
    }

    @EventSubscriber
    public void onRenameEvent(VirtualFileSystemRenameEvent event) {
        _queue.moved(event.getSource().getPath(), event.getImmutableInode().getPath());
    }

    private interface Task {
        void run() throws FileNotFoundException;
    }

    /** Runs the task on the thread of the plugin, never in a transfer */
    private void submit(DirectoryHandle dir, Task task) {
        ScheduledThreadPoolExecutor executor = _executor;
        if (executor == null) {
            return;
        }
        if (_waiting.incrementAndGet() > _settings.queueMax()) {
            _waiting.decrementAndGet();
            logger.warn("{} is not checked, queue.max={} reached", dir.getPath(), _settings.queueMax());
            return;
        }
        try {
            executor.execute(guarded(() -> {
                _waiting.decrementAndGet();
                try {
                    task.run();
                } catch (FileNotFoundException e) {
                    logger.debug("{} is gone, not checked", dir.getPath(), e);
                }
            }));
        } catch (RejectedExecutionException e) {
            _waiting.decrementAndGet();
            logger.debug("{} is not checked, the plugin is stopping", dir.getPath());
        }
    }

    /** An exception would end the timer */
    private static Runnable guarded(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException | StackOverflowError e) {
                logger.error("Error in the rules check", e);
            }
        };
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
        RuleSetRegistry registry = _registry.reload(settings.files(), file -> {
            String problem = settings.invalid().get(file);
            if (problem != null) {
                throw new RuleFileException(file, 0, problem);
            }
            return source.load(file);
        });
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

    private interface Evaluation {
        Findings run(RuleSet set, String name, RegexBudget regex);
    }

    /**
     * Checks a name without storing or reporting anything.
     *
     * @param path the path of the release directory, which need not exist
     * @return null if no rule set is bound to the path
     */
    public StageResult checkName(String path) throws NoResultException {
        return check(path, NameCheck.class, (set, name, regex) -> set.checkName(name, regex));
    }

    /**
     * Checks the packaging without storing or reporting anything.
     *
     * @return null if no rule set is bound to the path, or it has no pack.* rules
     */
    StageResult checkPack(String path, ReleaseFiles files) throws NoResultException {
        return check(path, PackCheck.class, (set, name, regex) -> set.checkPack(name, files, regex));
    }

    /**
     * Checks the media data without storing or reporting anything.
     *
     * @return null if no rule set is bound to the path, or it has no media.* rules
     */
    StageResult checkMedia(String path, MediaFiles files) throws NoResultException {
        return check(path, MediaCheck.class, (set, name, regex) -> set.checkMedia(name, files, regex));
    }

    private StageResult check(String path, Class<? extends Check> kind, Evaluation evaluation)
            throws NoResultException {
        RulesCheckSettings settings = _settings;
        RuleSet set = getRuleSet(path);
        if (set == null || (kind != NameCheck.class && !set.has(kind))) {
            return null;
        }
        String name = path.substring(path.lastIndexOf('/') + 1);
        Findings result = evaluation.run(set, name, new RegexBudget(settings.limits().regexMillis()));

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

    /** @return the results of all stages that apply to this directory, by stage. Nothing is stored or reported */
    Map<String, StageResult> checkAll(DirectoryHandle dir) throws NoResultException, FileNotFoundException {
        Map<String, StageResult> results = new LinkedHashMap<>();
        StageResult name = checkName(dir.getPath());
        if (name != null) {
            results.put(RulesCheckResult.STAGE_NAME, name);
            StageResult pack = checkPack(dir.getPath(), ReleaseReader.read(dir).files());
            if (pack != null) {
                results.put(RulesCheckResult.STAGE_PACK, pack);
            }
            StageResult media = checkMedia(dir.getPath(), mediaFiles(dir));
            if (media != null) {
                results.put(RulesCheckResult.STAGE_MEDIA, media);
            }
        }
        return results;
    }

    /** As {@link #checkAll}, and stores, logs and announces the results */
    Map<String, StageResult> checkAllAndStore(DirectoryHandle dir, String username) throws FileNotFoundException {
        Map<String, StageResult> results = new LinkedHashMap<>();
        StageResult name = checkAndStore(dir, username);
        if (name == null) {
            return results;
        }
        results.put(RulesCheckResult.STAGE_NAME, name);
        ReleaseFiles files = ReleaseReader.read(dir).files();
        StageResult pack = packResult(dir, files);
        if (pack != null) {
            results.put(RulesCheckResult.STAGE_PACK, pack);
        }
        if (files.uncertain() == null || !isProvisional(stored(dir))) {
            // otherwise the check that is still to come would be lost for a result that says nothing
            store(dir, RulesCheckResult.STAGE_PACK, pack, null);
            if (pack != null) {
                report(dir, RulesCheckResult.STAGE_PACK, pack, username);
            }
        }
        StageResult media = mediaResult(dir);
        store(dir, RulesCheckResult.STAGE_MEDIA, media, null);
        if (media != null) {
            results.put(RulesCheckResult.STAGE_MEDIA, media);
            report(dir, RulesCheckResult.STAGE_MEDIA, media, username);
        }
        return results;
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
        if (result == null) {
            synchronized (_storeLock) {
                if (stored(dir) != null && mayForget(dir)) {
                    // Moved out of the reach of the rule sets: the old result says nothing about the new place
                    dir.removePluginMetaData(RulesCheckResult.RULESCHECK);
                }
            }
            return null;
        }
        store(dir, RulesCheckResult.STAGE_NAME, result, null);
        report(dir, RulesCheckResult.STAGE_NAME, result, username);
        return result;
    }

    /**
     * @return whether results that no longer apply can be removed. Not while a rule file is rejected, it can be the one
     * of this directory, and not when a binding gave no result
     */
    private boolean mayForget(DirectoryHandle dir) {
        if (_registry.getSlots().stream().anyMatch(slot -> slot.error() != null)) {
            return false;
        }
        try {
            getRuleSet(dir.getPath());
            return true;
        } catch (NoResultException e) {
            return false;
        }
    }

    /** The directory was moved: another rule set can apply to what was checked before */
    void recheckFiles(DirectoryHandle dir, String username) {
        submit(dir, () -> {
            RulesCheckResult stored = stored(dir);
            if (stored != null && stored.getStage(RulesCheckResult.STAGE_PACK) != null && !isProvisional(stored)) {
                storeIfNew(dir, RulesCheckResult.STAGE_PACK, packResult(dir, ReleaseReader.read(dir).files()),
                        username);
            }
            if (stored != null && stored.getStage(RulesCheckResult.STAGE_MEDIA) != null) {
                storeIfNew(dir, RulesCheckResult.STAGE_MEDIA, mediaResult(dir), username);
            }
        });
    }

    /** Stores the result, and reports it if it says something else than the one before */
    private void storeIfNew(DirectoryHandle dir, String stage, StageResult result, String username)
            throws FileNotFoundException {
        RulesCheckResult stored = stored(dir);
        StageResult before = stored == null ? null : stored.getStage(stage);
        store(dir, stage, result, null);
        if (result != null && !result.sameAs(before)) {
            report(dir, stage, result, username);
        }
    }

    /** The mediainfo plugin has read a file in this directory (the release, or its sample directory) */
    void mediaRead(DirectoryHandle dir) throws FileNotFoundException {
        DirectoryHandle release = releaseOf(dir);
        if (release != null) {
            StageResult result = mediaResult(release);
            if (result != null) {
                // The event does not have the user. Several files of a release often give the same result
                storeIfNew(release, RulesCheckResult.STAGE_MEDIA, result, release.getUsername());
            }
        }
    }

    /** The race in this directory (the release, or a CD1 in it) is complete */
    void completed(DirectoryHandle dir, String username) throws FileNotFoundException {
        DirectoryHandle release = releaseOf(dir);
        if (release == null) {
            return;
        }
        StageResult result = packResult(release, ReleaseReader.read(release).files());
        if (result == null || StageResult.SKIPPED.equals(result.getStatus())) {
            store(release, RulesCheckResult.STAGE_PACK, result, null);
            return;
        }
        RulesCheckSettings settings = _settings;
        result = result.withStatus(StageResult.PROVISIONAL);
        long due = result.getTime() + TimeUnit.MINUTES.toMillis(settings.packSettle());
        if (!_queue.add(new PendingCheck(release.getPath(), result.getTime(), username, due), settings.queueMax())) {
            logger.warn("The packaging of {} is not checked, queue.max={} reached", release.getPath(),
                    settings.queueMax());
            return;
        }
        store(release, RulesCheckResult.STAGE_PACK, result, null);
        _queue.save();
        if (settings.packProvisional() && !result.getViolations().isEmpty()) {
            publish(release, RulesCheckResult.STAGE_PACK, result, username);
        }
    }

    /** Makes the packaging results final whose time has come */
    void settleDue(long now) {
        if (!_settings.enabled()) {
            return;
        }
        for (PendingCheck check : _queue.due(now)) {
            PendingCheck next;
            try {
                next = settle(check, now);
            } catch (RuntimeException e) {
                logger.error("Error while checking the packaging of {}", check.getPath(), e);
                next = retry(check, now);
            }
            _queue.replace(check, next);
        }
        _queue.save();
    }

    /** @return the entry to try again later, null when this release is done */
    private PendingCheck settle(PendingCheck check, long now) {
        DirectoryHandle dir = new DirectoryHandle(check.getPath());
        try {
            if (!isProvisional(stored(dir), check.getToken()) || !isRelease(dir)) {
                // Another directory with the same name, checked by SITE RULESCHECK meanwhile, or nuked
                return null;
            }
            ReleaseReader reader = ReleaseReader.read(dir);
            long quiet = reader.newest() + TimeUnit.MINUTES.toMillis(_settings.packSettle());
            if (quiet > now && reader.newest() <= now) {
                return check.postponed(quiet);
            }
            if (reader.files().uncertain() != null && check.getRetries() < MAX_RETRIES) {
                logger.debug("The packaging of {} is checked later: {}", dir.getPath(), reader.files().uncertain());
                return retry(check, now);
            }
            StageResult result = packResult(dir, reader.files());
            if (result == null && !mayForget(dir)) {
                return retry(check, now);
            }
            if (store(dir, RulesCheckResult.STAGE_PACK, result, check.getToken()) && result != null) {
                report(dir, RulesCheckResult.STAGE_PACK, result, check.getUsername());
            }
            return null;
        } catch (FileNotFoundException e) {
            return check.isMissing() ? null : check.missed(now + TimeUnit.SECONDS.toMillis(TICK_SECONDS));
        } catch (ClassCastException e) {
            // a file with the name of the release
            return null;
        }
    }

    private PendingCheck retry(PendingCheck check, long now) {
        return check.getRetries() >= MAX_RETRIES ? null
                : check.retried(now + TimeUnit.MINUTES.toMillis(Math.max(1, _settings.packSettle())));
    }

    SettleQueue getQueue() {
        return _queue;
    }

    /** @return null if no pack.* rules apply, also when a binding gave no result */
    private StageResult packResult(DirectoryHandle dir, ReleaseFiles files) {
        try {
            return checkPack(dir.getPath(), files);
        } catch (NoResultException e) {
            logger.warn("Cannot find the rule set of {}, a binding gave no result: {}", dir.getPath(), e.getMessage());
            return null;
        }
    }

    private static MediaFiles mediaFiles(DirectoryHandle dir) throws FileNotFoundException {
        return MediaInfoPlugin.isPresent() ? MediaReader.read(dir) : MediaFiles.NONE;
    }

    /** @return null if no media.* rules apply, also when a binding gave no result */
    private StageResult mediaResult(DirectoryHandle dir) throws FileNotFoundException {
        try {
            return checkMedia(dir.getPath(), mediaFiles(dir));
        } catch (NoResultException e) {
            logger.warn("Cannot find the rule set of {}, a binding gave no result: {}", dir.getPath(), e.getMessage());
            return null;
        }
    }

    /** @return the stored results, null if there are none */
    static RulesCheckResult stored(DirectoryHandle dir) throws FileNotFoundException {
        try {
            return dir.getPluginMetaData(RulesCheckResult.RULESCHECK);
        } catch (KeyNotFoundException e) {
            return null;
        }
    }

    private static boolean isProvisional(RulesCheckResult stored) {
        StageResult pack = stored == null ? null : stored.getStage(RulesCheckResult.STAGE_PACK);
        return pack != null && StageResult.PROVISIONAL.equals(pack.getStatus());
    }

    private static boolean isProvisional(RulesCheckResult stored, long token) {
        return isProvisional(stored) && stored.getStage(RulesCheckResult.STAGE_PACK).getTime() == token;
    }

    /**
     * Replaces the result of one stage.
     *
     * @param result null to remove it
     * @param token  only if the stored packaging result is the provisional one with this time, null for always
     * @return whether it was stored
     */
    private boolean store(DirectoryHandle dir, String stage, StageResult result, Long token)
            throws FileNotFoundException {
        synchronized (_storeLock) {
            RulesCheckResult stored = stored(dir);
            if (token != null && !isProvisional(stored, token)) {
                return false;
            }
            if (result != null || (stored != null && stored.getStage(stage) != null && mayForget(dir))) {
                dir.addPluginMetaData(RulesCheckResult.RULESCHECK,
                        (stored == null ? new RulesCheckResult() : stored).withStage(stage, result));
            }
            return true;
        }
    }

    /** Writes a result to the audit log, and announces it if a rule failed */
    private void report(DirectoryHandle dir, String stage, StageResult result, String username) {
        for (RuleViolation violation : result.getViolations()) {
            audit.info("VIOLATION path={} set={}/{} rule={} stage={} action={} user={}: {}{}", clean(dir.getPath()),
                    result.getRuleSet(), result.getVersion(), violation.getRuleId(), stage, violation.getAction(),
                    username, violation.getMessage(),
                    violation.getDetail().isEmpty() ? "" : " (" + violation.getDetail() + ")");
        }
        if (!result.getUnknownRules().isEmpty()) {
            audit.info("NO RESULT path={} set={}/{} stage={} rules={}", clean(dir.getPath()), result.getRuleSet(),
                    result.getVersion(), stage, String.join(",", result.getUnknownRules()));
        }
        if (StageResult.FAIL.equals(result.getStatus())) {
            publish(dir, stage, result, username);
        }
    }

    private static void publish(DirectoryHandle dir, String stage, StageResult result, String username) {
        if (isHidden(dir)) {
            audit.info("NOT ANNOUNCED path={}: hidden by a privpath line of perms.conf", clean(dir.getPath()));
            return;
        }
        GlobalContext.getEventService().publishAsync(new RulesCheckEvent(username, dir, stage, result));
    }

    /** @return whether a privpath rule hides the directory, or one above it. Also when it is gone */
    static boolean isHidden(DirectoryHandle dir) {
        try {
            for (DirectoryHandle d = dir; !d.isRoot(); d = d.getParent()) {
                if (isHiddenByItself(d)) {
                    return true;
                }
            }
            return false;
        } catch (FileNotFoundException e) {
            return true;
        }
    }

    /**
     * @return whether a privpath rule hides this file or directory; the directories above it are not looked at. A rule
     * that lets in everyone, or everyone but some ("!=leech *"), hides nothing here
     */
    static boolean isHiddenByItself(InodeHandle inode) throws FileNotFoundException {
        if (!inode.isHidden(null)) {
            return false;
        }
        PathPermission rule = GlobalContext.getConfig().getVFSPermissions()
                .checkPathPermissionDecision("privpath", null, inode).matchedRule();
        return rule != null && !rule.isOpenToOthers();
    }

    /** @return the release this directory is, or is in; null if there is none */
    private static DirectoryHandle releaseOf(DirectoryHandle dir) {
        for (int i = 0; i < MAX_LEVELS && !dir.isRoot(); i++) {
            if (isRelease(dir)) {
                return dir;
            }
            dir = dir.getParent();
        }
        return null;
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
