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
package org.drftpd.traffic.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.common.slave.TransferStatus;
import org.drftpd.common.slave.TransferIndex;
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.extensibility.ServiceTypes;
import org.drftpd.common.misc.CaseInsensitiveHashMap;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.common.util.PropertyHelper;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.dataconnection.event.SlowTransferEvent;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.slave.network.Transfer;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * @author CyBeR
 * @version $Id: TrafficManager.java 1925 2009-06-15 21:46:05Z CyBeR $
 */

public class TrafficManager implements PluginInterface {
    private static final Logger logger = LogManager.getLogger(TrafficManager.class);

    private CaseInsensitiveHashMap<String, Class<? extends TrafficType>> _typesMap;

    private ArrayList<TrafficType> _traffictypes;

    /** Opt-in "dual" rules (same user, several transfers in the same release). Empty unless configured. */
    private volatile List<DualRule> _dualRules = new ArrayList<>();

    private final Map<String, Long> _dualLastFired = new HashMap<>();

    private ScheduledExecutorService _dualScheduler;

    private static final long DUAL_SCAN_INTERVAL_SECONDS = 5;

    /** Opt-in stall detection (x.stalltime), only running while a type sets it */
    private ScheduledExecutorService _stallScheduler;

    private final ExecutorService _stallActions = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "TrafficManager stall action");
        t.setDaemon(true);
        return t;
    });

    private static final long STALL_SCAN_INTERVAL_SECONDS = 1;

    private final KickHistory _history = new KickHistory(new File(KickHistory.FILE));

    public static TrafficManager getTrafficManager() {
        for (PluginInterface plugin : GlobalContext.getGlobalContext().getPlugins()) {
            if (plugin instanceof TrafficManager) {
                return (TrafficManager) plugin;
            }
        }
        throw new RuntimeException("TrafficManager plugin is not loaded.");
    }

    @Override
    public void startPlugin() {
        AnnotationProcessor.process(this);
        loadConf();
        logger.debug("Started TrafficManager Plugin");
    }

    @Override
    public void stopPlugin(String reason) {
        AnnotationProcessor.unprocess(this);
        _traffictypes = new ArrayList<>();
        _dualRules = new ArrayList<>();
        stopDualScanner();
        stopStallScanner();
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Received reload event, reloading");
        loadConf();
    }

    /*
     * Returns the Traffic type corresponding with the .conf file
     * and which Traffic number the loop is on
     */
    private TrafficType getTrafficType(int count, String type, Properties props) {
        TrafficType trafficType = null;
        Class<?>[] SIG = {Properties.class, int.class, String.class};

        if (!_typesMap.containsKey(type)) {
            // if we can't find one filter that will be enough to brake the whole chain.
            logger.error("Traffic Type: {} wasn't loaded.", type);

        } else {
            try {
                Class<? extends TrafficType> clazz = _typesMap.get(type);
                trafficType = clazz.getConstructor(SIG).newInstance(props, count, type.toLowerCase());
            } catch (Exception e) {
                logger.error("Unable to load TrafficType for section {}.type={}", count, type, e);
            }
        }
        return trafficType;
    }

    private void initTypes() {
        CaseInsensitiveHashMap<String, Class<? extends TrafficType>> typesMap = new CaseInsensitiveHashMap<>();

        Set<Class<? extends TrafficType>> trafficTypes = ServiceTypes.find(TrafficType.class);
        for (Class<? extends TrafficType> trafficType : trafficTypes) {
            String simpleName = trafficType.getSimpleName().replace("Traffic", "");
            typesMap.put(simpleName, trafficType);
        }
        logger.debug("Loaded Traffic Manager Types: {}", typesMap.keySet().toString());
        _typesMap = typesMap;
    }


    public void loadConf() {
        initTypes();
        _traffictypes = new ArrayList<>();
        List<DualRule> dualRules = new ArrayList<>();
        Properties props = ConfigLoader.loadPluginConfig("traffic.conf");
        int count = 1;
        String type;
        while ((type = PropertyHelper.getProperty(props, count + ".type", null)) != null) {
            logger.debug("Checking for [{}]", count + ".type");
            if (type.trim().equalsIgnoreCase("dual")) {
                DualRule rule = loadDualRule(count, props);
                if (rule != null) {
                    dualRules.add(rule);
                }
                count++;
                continue;
            }
            TrafficType trafficType = getTrafficType(count, type, props);
            if (trafficType != null) {
                _traffictypes.add(trafficType);
            }
            count++;
        }
        _dualRules = dualRules;
        synchronized (_dualLastFired) {
            _dualLastFired.clear();
        }
        stopDualScanner();
        if (!dualRules.isEmpty()) {
            startDualScanner();
        }
        stopStallScanner();
        if (_traffictypes.stream().anyMatch(TrafficType::hasStallTime)) {
            startStallScanner();
        }
        _history.setSize(KickHistory.parseSize(props.getProperty("history.size")));
        logger.info("Succesfully processed [{}] config statements", count);
        logger.info("Registered traffic types:");
        for (TrafficType tt : getTrafficTypes()) {
            logger.info("- {}", tt.getName());
        }
    }

    /*
     * Builds a dual rule: x.action (default/kick/ban) selects the existing type used to act.
     * The action type is only wrapped, never registered, so it can not affect normal transfers.
     * The event type is prefixed with "dual-" so the dual announcer (and not the slow-transfer one) announces it.
     */
    private DualRule loadDualRule(int count, Properties props) {
        String action = PropertyHelper.getProperty(props, count + ".action", "default").trim().toLowerCase();
        try {
            Class<? extends TrafficType> clazz = _typesMap.get(action);
            if (clazz == null) {
                throw new RuntimeException("Unknown " + count + ".action=" + action + " - Skipping Config");
            }
            TrafficType delegate = clazz.getConstructor(Properties.class, int.class, String.class)
                    .newInstance(props, count, "dual-" + action);
            return new DualRule(props, count, delegate);
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            logger.error("Unable to load Dual rule {}: {}", count, cause.getMessage(), cause);
            return null;
        }
    }

    private synchronized void startDualScanner() {
        _dualScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "TrafficManager dual scanner");
            t.setDaemon(true);
            return t;
        });
        _dualScheduler.scheduleWithFixedDelay(this::scanDual, DUAL_SCAN_INTERVAL_SECONDS,
                DUAL_SCAN_INTERVAL_SECONDS, TimeUnit.SECONDS);
        logger.info("Dual transfer detection enabled with {} rule(s)", _dualRules.size());
    }

    private synchronized void stopDualScanner() {
        if (_dualScheduler != null) {
            _dualScheduler.shutdownNow();
            _dualScheduler = null;
        }
    }

    private void scanDual() {
        try {
            List<DualRule> rules = _dualRules;
            if (rules.isEmpty()) {
                return;
            }
            List<DualCheck.Sample> samples = DualRule.collect();
            Set<String> handled = new HashSet<>();
            long now = System.currentTimeMillis();
            synchronized (_dualLastFired) {
                long maxCooldownMs = 0;
                for (DualRule rule : rules) {
                    maxCooldownMs = Math.max(maxCooldownMs, rule.getCooldownMs());
                }
                DualRule.purgeExpired(_dualLastFired, now, maxCooldownMs);
                for (DualRule rule : rules) {
                    rule.run(samples, handled, _dualLastFired, now);
                }
            }
        } catch (Throwable t) {
            // never let the scheduled task die
            logger.error("Error while scanning for dual transfers", t);
        }
    }

    private synchronized void startStallScanner() {
        // a scanner of its own state: stopping never has to wait for a running scan
        StallTracker tracker = new StallTracker();
        _stallScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "TrafficManager stall scanner");
            t.setDaemon(true);
            return t;
        });
        _stallScheduler.scheduleWithFixedDelay(() -> scanStalls(tracker), STALL_SCAN_INTERVAL_SECONDS,
                STALL_SCAN_INTERVAL_SECONDS, TimeUnit.SECONDS);
        logger.info("Stalled transfer detection enabled");
    }

    private synchronized void stopStallScanner() {
        if (_stallScheduler != null) {
            _stallScheduler.shutdownNow();
            _stallScheduler = null;
        }
    }

    private void scanStalls(StallTracker tracker) {
        try {
            Set<String> running = new HashSet<>();
            for (BaseFtpConnection conn : GlobalContext.getConnectionManager().getConnections()) {
                try {
                    checkStall(conn, tracker, running);
                } catch (RuntimeException e) {
                    logger.debug("Skipping connection while looking for stalled transfers", e);
                }
            }
            tracker.retain(running);
        } catch (Throwable t) {
            // never let the scheduled task die
            logger.error("Error while scanning for stalled transfers", t);
        }
    }

    private void checkStall(BaseFtpConnection conn, StallTracker tracker, Set<String> running) {
        if (!conn.isAuthenticated()) {
            return;
        }
        User user;
        try {
            user = conn.getUser();
        } catch (NoSuchUserException e) {
            return;
        }
        // never the monitor of the connection: it is held while a reply waits for the client to read it
        TransferState ts = conn.getTransferState();
        boolean isStor;
        FileHandle file;
        RemoteSlave slave;
        TransferIndex index;
        TransferStatus status;
        synchronized (ts) {
            if (!ts.isTransfering()) {
                return;
            }
            char direction = ts.getDirection();
            if (direction != Transfer.TRANSFER_RECEIVING_UPLOAD && direction != Transfer.TRANSFER_SENDING_DOWNLOAD) {
                return;
            }
            isStor = direction == Transfer.TRANSFER_RECEIVING_UPLOAD;
            file = ts.getTransferFile();
            slave = ts.getTransferSlave();
            index = ts.getTransferIndex();
            status = ts.getLastStatus();
        }
        if (status.isFinished()) {
            return;
        }
        TrafficType type = findType(getTrafficTypes(), user, file.getParent().getPath(), isStor);
        if (type == null || !type.hasStallTime()) {
            return;
        }
        // a download of a file which is still being uploaded waits for the uploader
        if (!isStor && isUploading(file)) {
            return;
        }
        String key = slave.getName() + ":" + index;
        running.add(key);
        long stallTime = type.getStallTime(isStor);
        if (!tracker.stalled(key, status.getTransfered(), status.getElapsed(), System.nanoTime(), stallTime,
                type.getGrace()) || !type.isActivated(file)) {
            return;
        }
        tracker.acted(key);
        long bytes = status.getTransfered();
        long speed = status.getXferSpeed();
        // not on the scanner thread: a kick writes to the client, which may not be reading
        _stallActions.execute(() -> {
            try {
                if (!abortIfStillStalled(ts, index, slave, bytes)) {
                    return;
                }
                logger.info("Stalled transfer: {} of {} by {}, no data for {} seconds",
                        isStor ? "upload" : "download", file.getPath(), user.getName(), stallTime / 1000);
                GlobalContext.getEventService().publish(new SlowTransferEvent(user, file, isStor, conn,
                        type.getMinSpeed(), speed, bytes, slave.getName()));
            } catch (RuntimeException e) {
                logger.error("Error while acting on a stalled transfer of {}", user.getName(), e);
            }
        });
    }

    /*
     * Aborts the transfer, unless it has ended or moved since it was looked at: the connection may be on its
     * next transfer by now. Whatever the type, a stalled transfer is aborted.
     */
    static boolean abortIfStillStalled(TransferState ts, TransferIndex index, RemoteSlave slave, long bytes) {
        synchronized (ts) {
            if (!ts.isTransfering() || ts.getTransferSlave() != slave || !index.equals(ts.getTransferIndex())) {
                return false;
            }
            TransferStatus status = ts.getLastStatus();
            if (status.isFinished() || status.getTransfered() != bytes) {
                return false;
            }
            ts.abort("Transfer stalled");
            return true;
        }
    }

    private static boolean isUploading(FileHandle file) {
        try {
            return file.isUploading();
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    /*
     * The first matching type wins, null if none does
     */
    static TrafficType findType(List<TrafficType> types, User user, String path, boolean isStor) {
        for (TrafficType type : types) {
            if (type.matches(user, path, isStor)) {
                return type;
            }
        }
        return null;
    }

    KickHistory getHistory() {
        return _history;
    }

    /*
     * Every action of a type (also of the dual rules) is announced with this event, so this is what is recorded
     */
    @EventSubscriber
    public void onTrafficTypeEvent(TrafficTypeEvent event) {
        if (!_history.isEnabled()) {
            return;
        }
        _history.add(new KickHistory.Entry(event.getUser().getName(), event.getFile().getParent().getPath(),
                event.getFile().getName(), event.getSpeed(), event.getMinSpeed(), event.getType(),
                System.currentTimeMillis()));
    }

    /*
     * Returns a copy of the current traffic types
     */
    public ArrayList<TrafficType> getTrafficTypes() {
        return new ArrayList<>(_traffictypes);
    }

    /*
     * Used for receiving a slow transfer event
     */
    @EventSubscriber
    public void onSlowTransferEvent(SlowTransferEvent event) {
        TrafficType trafficType = findType(getTrafficTypes(), event.getUser(), event.getFile().getParent().getPath(),
                event.isStor());
        // x.activateat: a type which matched but where the release is not complete enough yet does nothing
        // (and, as for any matching type, no later type is tried)
        if (trafficType == null || !trafficType.isActivated(event.getFile())) {
            return;
        }
        trafficType.doAction(event.getUser(), event.getFile(), event.isStor(), event.getMinSpeed(), event.getSpeed(),
                event.getTransfered(), event.getConn(), event.getSlaveName());
    }
}


