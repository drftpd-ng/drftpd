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
package org.drftpd.srr.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.zipscript.master.sfv.event.SFVMemberTransferEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Builds SRR files after a race completes (SFV finished) in the configured sections, and on SITE SRR. All builds run
 * one at a time on a single worker thread.
 */
public class SrrManager implements PluginInterface {
    private static final Logger logger = LogManager.getLogger(SrrManager.class);

    private volatile SrrConfig _config;
    private ScheduledExecutorService _executor;
    private final Set<String> _pending = ConcurrentHashMap.newKeySet();

    public static SrrManager getSrrManager() {
        for (PluginInterface plugin : GlobalContext.getGlobalContext().getPlugins()) {
            if (plugin instanceof SrrManager) {
                return (SrrManager) plugin;
            }
        }
        throw new RuntimeException("SRR plugin is not loaded.");
    }

    @Override
    public void startPlugin() {
        _executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "SRR builder");
            t.setDaemon(true);
            return t;
        });
        loadConfig();
        AnnotationProcessor.process(this);
    }

    @Override
    public void stopPlugin(String reason) {
        AnnotationProcessor.unprocess(this);
        if (_executor != null) {
            _executor.shutdownNow();
        }
        _pending.clear();
    }

    private void loadConfig() {
        try {
            _config = SrrConfig.parse(ConfigLoader.loadPluginConfig("srr.conf"));
            logger.debug("SRR: automatic builds in sections {}", _config.getSections());
        } catch (RuntimeException e) {
            _config = null;
            logger.error("srr.conf: {} - SRR building is disabled until the file is fixed and reloaded",
                    e.getMessage());
        }
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        loadConfig();
    }

    @EventSubscriber
    public void onSFVMemberTransferEvent(SFVMemberTransferEvent event) {
        SrrConfig config = _config;
        if (config == null || config.getSections().isEmpty() || !event.getSFVStatus().isFinished()) {
            return;
        }
        DirectoryHandle dir = event.getDirectory();
        SectionInterface section = GlobalContext.getGlobalContext().getSectionManager().lookup(dir);
        if (!config.isAutoSection(section.getName())) {
            return;
        }
        try {
            if (Files.exists(target(dir, config))) {
                // Not rebuilt automatically: SITE SRR does that
                return;
            }
        } catch (IllegalArgumentException e) {
            logger.debug("SRR: no SRR for {}: {}", dir.getPath(), e.getMessage());
            return;
        }
        if (_pending.add(dir.getPath())) {
            logger.debug("SRR: {} complete, building in {}s", dir.getPath(), config.getDelaySeconds());
            _executor.schedule(() -> autoBuild(dir, 0), config.getDelaySeconds(), TimeUnit.SECONDS);
        }
    }

    private void autoBuild(DirectoryHandle dir, int attempt) {
        boolean done = true;
        try {
            SrrConfig config = _config;
            if (config == null) {
                return;
            }
            // the last attempt goes without the samples that are still missing
            BuildResult result = buildAndStore(dir, config, attempt < config.getRetryMax());
            if (result.getStatus() == BuildResult.Status.RETRY) {
                if (attempt < config.getRetryMax()) {
                    logger.info("SRR: {}: {}, retrying in {}s", dir.getPath(), result.getMessage(),
                            config.getRetryDelaySeconds());
                    _executor.schedule(() -> autoBuild(dir, attempt + 1), config.getRetryDelaySeconds(),
                            TimeUnit.SECONDS);
                    done = false;
                } else {
                    logger.warn("SRR: giving up on {} after {} attempts: {}", dir.getPath(), attempt + 1,
                            result.getMessage());
                }
            }
        } catch (RuntimeException e) {
            logger.error("SRR: build of {} failed", dir.getPath(), e);
        } finally {
            if (done) {
                _pending.remove(dir.getPath());
            }
        }
    }

    /**
     * Builds (or rebuilds) the SRR of a directory on the worker thread.
     *
     * @return null when srr.conf is invalid; a FAILED result when the plugin is stopped or stopping
     */
    public Future<BuildResult> submitManual(DirectoryHandle dir) {
        SrrConfig config = _config;
        if (config == null) {
            return null;
        }
        ScheduledExecutorService executor = _executor;
        if (executor == null) {
            return CompletableFuture.completedFuture(BuildResult.of(BuildResult.Status.FAILED, "the SRR plugin is not running"));
        }
        try {
            return executor.submit(() -> buildAndStore(dir, config, false));
        } catch (RejectedExecutionException e) {
            // stopPlugin() shut the worker down
            return CompletableFuture.completedFuture(BuildResult.of(BuildResult.Status.FAILED, "the SRR plugin is stopping"));
        }
    }

    private BuildResult buildAndStore(DirectoryHandle dir, SrrConfig config, boolean waitForSamples) {
        if (!dir.exists()) {
            return BuildResult.of(BuildResult.Status.FAILED, dir.getPath() + " no longer exists");
        }
        Path target;
        try {
            target = target(dir, config);
        } catch (IllegalArgumentException e) {
            return BuildResult.of(BuildResult.Status.FAILED, e.getMessage());
        }
        BuildResult result = new SrrBuilder(config, SrrBuilder.appName(GlobalContext.VERSION))
                .build(new VfsReleaseSource(dir), waitForSamples);
        switch (result.getStatus()) {
            case BUILT:
                try {
                    SrrStore.write(target, result.getSrr());
                } catch (IOException e) {
                    logger.warn("SRR: cannot write {}: {}", target, e.getMessage());
                    return BuildResult.of(BuildResult.Status.FAILED, "cannot write " + target + ": " + e.getMessage());
                }
                logger.info("SRR: wrote {} for {} ({})", target, dir.getPath(), result.getMessage());
                return BuildResult.built(result.getSrr(), result.getMessage() + ", written to " + target);
            case SKIPPED_RAR5:
            case SKIPPED_NUKED:
            case NO_SFV:
            case NO_RAR:
                logger.info("SRR: skipped: {}", result.getMessage());
                return result;
            case RETRY:
                return result;
            default:
                logger.warn("SRR: build of {} failed: {}", dir.getPath(), result.getMessage());
                return result;
        }
    }

    static Path target(DirectoryHandle dir, SrrConfig config) {
        SectionInterface section = GlobalContext.getGlobalContext().getSectionManager().lookup(dir);
        String base = section.getBaseDirectory().getPath();
        String path = dir.getPath();
        String relative;
        if (base.equals("/")) {
            relative = path;
        } else if (path.startsWith(base + "/")) {
            relative = path.substring(base.length());
        } else {
            throw new IllegalArgumentException(path + " is not inside section " + section.getName());
        }
        return SrrStore.target(config.getSrrDir(), section.getName(), relative);
    }
}
