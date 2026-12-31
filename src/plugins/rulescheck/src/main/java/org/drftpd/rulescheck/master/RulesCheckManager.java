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
import org.drftpd.master.commands.approve.metadata.Approve;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.event.TransferEvent;
import org.drftpd.master.permissions.PathPermission;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.conf.DatedSection;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.master.vfs.event.VirtualFileSystemRenameEvent;
import org.drftpd.rulescheck.master.event.RulesCheckEvent;
import org.drftpd.rulescheck.master.metadata.RuleOverride;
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
import org.drftpd.rulescheck.master.rules.RuleSet.Rule;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks releases against the rule sets of the site (RFC 0011). Nothing is refused. A release is only nuked when both
 * the rule and actions.max say so, and by autonuke, which asks {@link #nukeReason} again right before.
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

    /** Releases handed to autonuke, whose own queue does not survive a restart */
    private final SettleQueue _nukes;

    private final Nuker _nuker;

    /** The entries of _nukes, by token, autonuke knows about since the start */
    private final Set<Long> _handedOver = ConcurrentHashMap.newKeySet();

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
        this(stateFile, autoNuker());
    }

    /** The jar of autonuke can be missing, then its classes cannot even be linked */
    private static Nuker autoNuker() {
        try {
            return new AutoNuker();
        } catch (LinkageError e) {
            return new Nuker() {
                @Override
                public String unavailable(DirectoryHandle release) {
                    return "the autonuke plugin is not installed";
                }

                @Override
                public void queue(DirectoryHandle release) {
                    // never asked to
                }

                @Override
                public boolean isQueued(String path) {
                    return false;
                }
            };
        }
    }

    RulesCheckManager(Path stateFile, Nuker nuker) {
        _queue = new SettleQueue(stateFile);
        _nukes = new SettleQueue(stateFile.resolveSibling("rulescheck-nukes.json"));
        _nuker = nuker;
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
        _nukes.load();
        _nuker.onRemoval(this::forgetRemoved);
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
        executor.scheduleWithFixedDelay(guarded(() -> watchNukes(System.currentTimeMillis())), TICK_SECONDS,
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
        _nuker.onRemoval(null);
        forgetRemoved();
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
        _nukes.moved(event.getSource().getPath(), event.getImmutableInode().getPath());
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
            RuleViolation violation = new RuleViolation(finding.rule().id(), action.configName(),
                    finding.rule().message(), clean(finding.detail()));
            violations.add(action == finding.rule().action() ? violation
                    : violation.limitedTo(action.configName(), "actions.max=" + settings.maxAction().configName()));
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
        Map<String, StageResult> results = evaluate(dir);
        for (Map.Entry<String, StageResult> stage : results.entrySet()) {
            stage.setValue(limited(dir, stage.getValue()));
        }
        return results;
    }

    /** What the rules and actions.max say, whether or not this release can be nuked */
    private Map<String, StageResult> evaluate(DirectoryHandle dir) throws NoResultException, FileNotFoundException {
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
                RulesCheckResult stored = stored(dir);
                if (stored != null && mayForget(dir)) {
                    // Moved out of the reach of the rule sets: the old result says nothing about the new place. The
                    // overrides stay, it can come back
                    if (stored.getOverrides().isEmpty()) {
                        dir.removePluginMetaData(RulesCheckResult.RULESCHECK);
                    } else {
                        dir.addPluginMetaData(RulesCheckResult.RULESCHECK, stored.withoutStages());
                    }
                }
            }
            return null;
        }
        result = limited(dir, result);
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
        submit(dir, () -> recheckMoved(dir, username));
    }

    void recheckMoved(DirectoryHandle dir, String username) throws FileNotFoundException {
        RulesCheckResult stored = stored(dir);
        if (stored != null && stored.getStage(RulesCheckResult.STAGE_PACK) != null && !isProvisional(stored)) {
            storeIfNew(dir, RulesCheckResult.STAGE_PACK, packResult(dir, ReleaseReader.read(dir).files()), username,
                    true);
        }
        if (stored != null && stored.getStage(RulesCheckResult.STAGE_MEDIA) != null) {
            storeIfNew(dir, RulesCheckResult.STAGE_MEDIA, mediaResult(dir), username, true);
        }
    }

    /**
     * Stores the result, and reports it if it says something else than the one before.
     *
     * @param moved whether the directory has another path since: autonuke only knows the old one
     */
    private void storeIfNew(DirectoryHandle dir, String stage, StageResult result, String username, boolean moved)
            throws FileNotFoundException {
        RulesCheckResult stored = stored(dir);
        StageResult before = stored == null ? null : stored.getStage(stage);
        store(dir, stage, result, null);
        if (result != null && !result.sameAs(before)) {
            report(dir, stage, result, username);
        } else if (result != null && moved && stored.getActive(result).stream().anyMatch(RulesCheckManager::isNuke)) {
            handOver(dir, result, username);
        }
    }

    /** The mediainfo plugin has read a file in this directory (the release, or its sample directory) */
    void mediaRead(DirectoryHandle dir) throws FileNotFoundException {
        DirectoryHandle release = releaseOf(dir);
        if (release != null) {
            StageResult result = mediaResult(release);
            if (result != null) {
                // The event does not have the user. Several files of a release often give the same result
                storeIfNew(release, RulesCheckResult.STAGE_MEDIA, result, release.getUsername(), false);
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
        result = result.withStatus(StageResult.PROVISIONAL).withViolations(result.getViolations().stream()
                .map(v -> limited(v, "not final")).toList());
        long due = result.getTime() + TimeUnit.MINUTES.toMillis(settings.packSettle());
        if (!_queue.add(new PendingCheck(release.getPath(), result.getTime(), username, due), settings.queueMax())) {
            logger.warn("The packaging of {} is not checked, queue.max={} reached", release.getPath(),
                    settings.queueMax());
            return;
        }
        store(release, RulesCheckResult.STAGE_PACK, result, null);
        _queue.save();
        if (settings.packProvisional() && !result.getViolations().isEmpty()) {
            List<RuleViolation> active = stored(release).getActive(result);
            if (!active.isEmpty()) {
                publish(release, RulesCheckResult.STAGE_PACK, result.withViolations(active), username);
            }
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

    SettleQueue getNukes() {
        return _nukes;
    }

    /** @return null if no pack.* rules apply, also when a binding gave no result */
    private StageResult packResult(DirectoryHandle dir, ReleaseFiles files) throws FileNotFoundException {
        try {
            return limited(dir, checkPack(dir.getPath(), files));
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
            return limited(dir, checkMedia(dir.getPath(), mediaFiles(dir)));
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
                        (stored == null ? new RulesCheckResult() : stored).withStage(stage, result, mayForget(dir)));
            }
            return true;
        }
    }

    /** Writes a result to the audit log, and announces it if a rule failed */
    private void report(DirectoryHandle dir, String stage, StageResult result, String username)
            throws FileNotFoundException {
        RulesCheckResult stored = stored(dir);
        List<RuleViolation> active = stored == null ? result.getViolations() : stored.getActive(result);
        for (RuleViolation violation : result.getViolations()) {
            audit.info("VIOLATION path={} set={}/{} rule={} stage={} action={} user={}: {}{}{}", clean(dir.getPath()),
                    result.getRuleSet(), result.getVersion(), violation.getRuleId(), stage,
                    active.contains(violation) ? violation.getAction() : "none, overridden",
                    username, violation.getMessage(),
                    violation.getDetail().isEmpty() ? "" : " (" + violation.getDetail() + ")",
                    violation.getLimit() == null ? "" : " [weaker than the rule says: " + violation.getLimit() + "]");
        }
        if (!result.getUnknownRules().isEmpty()) {
            audit.info("NO RESULT path={} set={}/{} stage={} rules={}", clean(dir.getPath()), result.getRuleSet(),
                    result.getVersion(), stage, String.join(",", result.getUnknownRules()));
        }
        if (StageResult.FAIL.equals(result.getStatus()) && !active.isEmpty()) {
            if (active.stream().anyMatch(RulesCheckManager::isNuke)) {
                handOver(dir, result, username);
            }
            publish(dir, stage, result.withViolations(active), username);
        }
    }

    private static boolean isNuke(RuleViolation violation) {
        return RuleAction.NUKE.configName().equals(violation.getAction());
    }

    private static RuleViolation limited(RuleViolation violation, String limit) {
        return isNuke(violation) ? violation.limitedTo(RuleAction.WARN.configName(), limit) : violation;
    }

    /** @return the result, with warn in place of nuke if this release cannot be nuked */
    private StageResult limited(DirectoryHandle dir, StageResult result) throws FileNotFoundException {
        if (result == null || result.getViolations().stream().noneMatch(RulesCheckManager::isNuke)) {
            return result;
        }
        String obstacle = obstacle(dir);
        if (obstacle == null) {
            obstacle = _nuker.unavailable(dir);
        }
        if (obstacle == null) {
            return result;
        }
        logger.warn("{} is not nuked: {}", dir.getPath(), obstacle);
        String limit = obstacle;
        return result.withViolations(result.getViolations().stream().map(v -> limited(v, limit)).toList());
    }

    /** @return why releases like this one are not nuked, whatever rules they break; null if they are */
    private String obstacle(DirectoryHandle dir) throws FileNotFoundException {
        if (getSlots().stream().anyMatch(slot -> slot.error() != null)) {
            // Another file could be bound to this directory, or the older version still in use be the wrong one
            return "a rule file was rejected, see SITE RULESET -status";
        }
        if (Approve.isApproved(dir)) {
            return "approved with SITE APPROVE";
        }
        User owner;
        try {
            owner = GlobalContext.getGlobalContext().getUserManager().getUserByNameUnchecked(dir.getUsername());
        } catch (NoSuchUserException | UserFileException e) {
            return "the user who made it cannot be looked up";
        }
        return GlobalContext.getConfig().checkPathPermission(RulesCheckPermissions.EXEMPT, owner, dir, false)
                ? RulesCheckPermissions.EXEMPT + " in perms.conf" : null;
    }

    /** Asks autonuke to nuke the release after the delay of autonuke.conf */
    void handOver(DirectoryHandle dir, StageResult result, String username) {
        // Not the time of the result: two releases can be checked in the same millisecond
        long token = UUID.randomUUID().getMostSignificantBits();
        PendingCheck entry = new PendingCheck(dir.getPath(), token, username, 0);
        boolean kept = _nukes.add(entry, _settings.queueMax());
        if (!kept) {
            logger.warn("The nuke of {} would be lost in a restart, queue.max={} reached", dir.getPath(),
                    _settings.queueMax());
        }
        _nuker.queue(dir);
        if (kept) {
            _handedOver.add(entry.getToken());
            _nukes.save();
        }
        audit.info("NUKE QUEUED path={} set={}/{} user={}", clean(dir.getPath()), result.getRuleSet(),
                result.getVersion(), username);
    }

    /**
     * Gives autonuke the releases it had before a restart back, once, and forgets those it is done with: nuked, fixed,
     * or removed with SITE DELQUEUE.
     */
    void watchNukes(long now) {
        if (!_settings.enabled()) {
            return;
        }
        for (PendingCheck entry : _nukes.due(now)) {
            if (_handedOver.contains(entry.getToken())) {
                forgetIfDone(entry);
                continue;
            }
            PendingCheck next = restore(entry, now);
            if (next == null) {
                done(entry);
            } else if (next != entry) {
                _nukes.replace(entry, next);
            }
        }
        _nukes.save();
    }

    /** What SITE DELQUEUE removed must not come back with the next start, which can be before the next look */
    void forgetRemoved() {
        _nukes.due(Long.MAX_VALUE).forEach(this::forgetIfDone);
        _nukes.save();
    }

    private void forgetIfDone(PendingCheck entry) {
        if (_handedOver.contains(entry.getToken()) && !_nuker.isQueued(entry.getPath())) {
            done(entry);
        }
    }

    private void done(PendingCheck entry) {
        _handedOver.remove(entry.getToken());
        _nukes.replace(entry, null);
        audit.info("NUKE DONE path={}: no longer in the queue of autonuke", clean(entry.getPath()));
    }

    private PendingCheck restore(PendingCheck entry, long now) {
        DirectoryHandle dir = new DirectoryHandle(entry.getPath());
        try {
            if (stored(dir) == null || !isRelease(dir)) {
                return null;
            }
            if (ReleaseReader.read(dir).files().uncertain() != null) {
                // The slaves connect one after the other. autonuke forgets a release that gives no result
                return entry.getRetries() >= MAX_RETRIES ? null
                        : entry.retried(now + TimeUnit.MINUTES.toMillis(5));
            }
            if (_nuker.unavailable(dir) != null) {
                return null;
            }
            _nuker.queue(dir);
            _handedOver.add(entry.getToken());
            return entry;
        } catch (FileNotFoundException | ClassCastException e) {
            return null;
        }
    }

    /**
     * Decides whether a release is nuked now. Everything is looked at again: the stored result must be for this name and
     * this version of the rule set, and the same rule must still fail.
     *
     * @return the reason for the nuke, null not to nuke. In any doubt the release is not nuked
     */
    String nukeReason(DirectoryHandle dir) {
        if (!_settings.enabled() || _settings.maxAction() != RuleAction.NUKE || !isRelease(dir)
                || Approve.isApproved(dir)) {
            return null;
        }
        try {
            RulesCheckResult stored = stored(dir);
            if (stored == null || stored.getStages().values().stream().noneMatch(s -> nukes(stored, s, dir))) {
                return null;
            }
            String obstacle = obstacle(dir);
            if (obstacle != null) {
                logger.info("{} is not nuked: {}", dir.getPath(), obstacle);
                return null;
            }
            Map<String, StageResult> current = evaluate(dir);
            for (Map.Entry<String, StageResult> stage : stored.getStages().entrySet()) {
                StageResult before = stage.getValue();
                StageResult now = current.get(stage.getKey());
                if (!nukes(stored, before, dir) || now == null || !now.getRuleSet().equals(before.getRuleSet())
                        || !now.getVersion().equals(before.getVersion())) {
                    continue;
                }
                List<String> failed = stored.getActive(before).stream().filter(RulesCheckManager::isNuke)
                        .map(RuleViolation::getRuleId).toList();
                for (RuleViolation violation : stored.getActive(now)) {
                    if (isNuke(violation) && failed.contains(violation.getRuleId())) {
                        return clean("rules " + now.getRuleSet() + "/" + now.getVersion() + " "
                                + violation.getRuleId() + ": " + violation.getMessage());
                    }
                }
            }
        } catch (NoResultException e) {
            logger.warn("{} is not nuked, a binding gave no result: {}", dir.getPath(), e.getMessage());
        } catch (FileNotFoundException e) {
            logger.debug("{} is gone, not nuked", dir.getPath(), e);
        }
        return null;
    }

    /** @return whether this stored result is final, made for the name the directory has now, and asks for a nuke */
    private static boolean nukes(RulesCheckResult stored, StageResult stage, DirectoryHandle dir) {
        return StageResult.FAIL.equals(stage.getStatus()) && dir.getName().equals(stage.getCheckedName())
                && stored.getActive(stage).stream().anyMatch(RulesCheckManager::isNuke);
    }

    /**
     * Sets a rule aside for a release: it is still checked, and no longer announced or acted on.
     *
     * @param ruleId the id of a rule of the rule set, or {@link RuleOverride#ALL}
     * @return the id as written in the rule set, null if no rule set applies or it has no such rule
     */
    String override(DirectoryHandle dir, String ruleId, String username, String reason)
            throws FileNotFoundException, NoResultException {
        RuleSet set = getRuleSet(dir.getPath());
        String id = set == null ? null : ruleId.equalsIgnoreCase(RuleOverride.ALL) ? RuleOverride.ALL
                : set.getRules().stream().map(Rule::id).filter(ruleId::equalsIgnoreCase).findFirst().orElse(null);
        if (id == null) {
            return null;
        }
        String text = clean(reason);
        synchronized (_storeLock) {
            RulesCheckResult stored = stored(dir);
            dir.addPluginMetaData(RulesCheckResult.RULESCHECK, (stored == null ? new RulesCheckResult() : stored)
                    .withOverride(new RuleOverride(set.getName(), set.getVersion(), id, username,
                            System.currentTimeMillis(), text)));
        }
        audit.info("OVERRIDE path={} set={}/{} rule={} user={}: {}", clean(dir.getPath()), set.getName(),
                set.getVersion(), id, username, text);
        return id;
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
