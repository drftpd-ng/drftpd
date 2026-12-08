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
package org.drftpd.zipscript.master.sfv;

import org.drftpd.master.cron.SafeTimerTask;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.util.Bytes;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.event.DirectoryFtpEvent;
import org.drftpd.master.event.TransferEvent;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.sitebot.AbstractAnnouncer;
import org.drftpd.master.sitebot.AnnounceWriter;
import org.drftpd.master.sitebot.SiteBot;
import org.drftpd.master.sitebot.config.AnnounceConfig;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.usermanager.util.UserTransferStats;
import org.drftpd.master.util.*;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.master.Percent;
import org.drftpd.zipscript.master.announce.ReleaseTypes;
import org.drftpd.zipscript.master.announce.TypeAwareBundle;
import org.drftpd.zipscript.master.announce.UpdateThrottle;
import org.drftpd.zipscript.common.sfv.SFVStatus;
import org.drftpd.zipscript.master.AnnounceThresholds;
import org.drftpd.zipscript.master.RaceNameMasker;
import org.drftpd.zipscript.master.sfv.event.SFVMemberTransferEvent;
import org.drftpd.zipscript.master.sfv.vfs.ZipscriptVFSDataSFV;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.*;

/**
 * @author djb61
 * @version $Id$
 */
public class SFVAnnouncer extends AbstractAnnouncer {

    public static final Key<Boolean> SFV_FIRST = new Key<>(SFVAnnouncer.class, "sfv_first");
    public static final Key<Boolean> SFV_HALFWAY = new Key<>(SFVAnnouncer.class, "sfv_halfway");
    public static final Key<Boolean> SFV_COMPLETE = new Key<>(SFVAnnouncer.class, "sfv_complete");
    private static final Logger logger = LogManager.getLogger(SFVAnnouncer.class);
    private Timer _timer;

    private final UpdateThrottle _updateThrottle = new UpdateThrottle();

    private AnnounceConfig _config;

    private ResourceBundle _bundle;


    public void initialise(AnnounceConfig config, ResourceBundle bundle) {
        _timer = new Timer();
        _config = config;
        _bundle = TypeAwareBundle.wrap(bundle);

        // Subscribe to events
        AnnotationProcessor.process(this);
    }

    public void stop() {
        _timer.cancel();
        AnnotationProcessor.unprocess(this);
    }

    public String[] getEventTypes() {
        return new String[]{"pre", "store.complete", "store.first", "store.halfway", "store.race", "store.update"};
    }

    public void setResourceBundle(ResourceBundle bundle) {
        _bundle = TypeAwareBundle.wrap(bundle);
    }

    @EventSubscriber
    public void onSFVMemberTransferEvent(SFVMemberTransferEvent sfvEvent) {
        if (sfvEvent.getSFVInfo().getSize() <= 0) {
            // an .sfv without a valid entry has no race to announce
            return;
        }
        ReleaseTypes.apply(_bundle, sfvEvent.getDirectory(), sfvEvent.getTransferFile().getName());
        try {
            outputSFVMemberSTOR(sfvEvent);
            outputSFVUpdate(sfvEvent);
        } finally {
            TypeAwareBundle.clearTypes();
        }
    }

    private void outputSFVMemberSTOR(SFVMemberTransferEvent sfvEvent) {
        Map<String, Object> env = new HashMap<>(SiteBot.GLOBAL_ENV);

        DirectoryHandle dir = sfvEvent.getDirectory();
        RaceNameMasker masker = RaceNameMasker.load();
        String maskSection = RaceNameMasker.sectionOf(dir);

        try {
            String username = sfvEvent.getUser().getName();
            SFVStatus sfvStatus = sfvEvent.getSFVStatus();

            //FIRST
            try {
                dir.getPluginMetaData(SFV_FIRST);
            } catch (KeyNotFoundException e) {
                // This is fine, FIRST not announced yet
                if (sfvStatus.getAvailable() >= 1 && sfvEvent.getSFVInfo().getSize() > 1) {
                    dir.addPluginMetaData(SFV_FIRST, true);
                    AnnounceWriter writer = _config.getPathWriter("store.first", dir);
                    if (writer != null) {
                        fillEnvSection(env, sfvEvent, writer, true);
                        env.put("files", Integer.toString(sfvEvent.getSFVInfo().getSize()));
                        env.put("expectedsize", (Bytes.formatBytes(
                                SFVTools.getSFVLargestFileBytes(dir, sfvEvent.getSFVData()) * sfvEvent.getSFVInfo().getSize())));
                        sayOutput(ReplacerUtils.jprintf("sfv.store.first", env, _bundle), writer);
                    }
                    return;
                }
            }

            //NEW RACER
            if ((sfvEvent.getSFVInfo().getSize() - sfvStatus.getMissing()) != 1) {
                for (Iterator<FileHandle> iter = SFVTools.getSFVFiles(dir, sfvEvent.getSFVData()).iterator(); iter.hasNext(); ) {
                    FileHandle sfvFileEntry = iter.next();

                    if (!sfvFileEntry.equals(sfvEvent.getTransferFile()) && sfvFileEntry.getUsername().equals(username)
                            && sfvFileEntry.getXfertime() > 0) {
                        break;
                    }

                    if (!iter.hasNext()) {
                        AnnounceWriter writer = _config.getPathWriter("store.race", dir);
                        if (writer != null) {
                            fillEnvSection(env, sfvEvent, writer, true);
                            env.put("filesleft",
                                    Integer.toString(sfvStatus.getMissing()));
                            env.put("percentdone", Percent.of(sfvStatus.getPresent(), sfvEvent.getSFVInfo().getSize()) + "%");
                            sayOutput(ReplacerUtils.jprintf("sfv.store.race", env, _bundle), writer);
                        }
                    }
                }
            }

            //HALFWAY
            try {
                dir.getPluginMetaData(SFV_HALFWAY);
            } catch (KeyNotFoundException e) {
                // This is fine, HALFWAY not announced yet
                int halfway = AnnounceThresholds.halfwayMissing(sfvEvent.getSFVInfo().getSize());
                if ((sfvStatus.getMissing() <= halfway) &&
                        AnnounceThresholds.load().halfwayAllowed(sfvEvent.getSFVInfo().getSize(), dir.getSize(),
                                () -> countRacers(dir, sfvEvent))) {
                    dir.addPluginMetaData(SFV_HALFWAY, true);
                    AnnounceWriter writer = _config.getPathWriter("store.halfway", dir);
                    if (writer != null) {
                        Collection<UploaderPosition> uploaders = RankUtils.userSort(SFVTools.getSFVFiles(dir, sfvEvent.getSFVData()),
                                "bytes", "high");

                        UploaderPosition stat = uploaders.iterator().next();

                        env.put("leadspeed", Bytes.formatBytes(stat.getXferspeed()) + "/s");
                        env.put("leadfiles", Integer.toString(stat.getFiles()));
                        env.put("leadsize", Bytes.formatBytes(stat.getBytes()));
                        env.put("leadpercent",
                                Percent.of(stat.getFiles(), sfvEvent.getSFVInfo().getSize()) +
                                        "%");
                        env.put("filesleft", Integer.toString(sfvStatus.getMissing()));

                        User leaduser = null;
                        try {
                            leaduser = GlobalContext.getGlobalContext().getUserManager()
                                    .getUserByName(stat.getUsername());
                        } catch (NoSuchUserException e3) {
                            logger.warn("User not found in user database: {}", stat.getUsername(), e3);
                        } catch (UserFileException e3) {
                            logger.warn("Error reading userfile for: {}", stat.getUsername(), e3);
                        }
                        String leadName = leaduser != null ? leaduser.getName() : stat.getUsername();
                        String leadGroup = leaduser != null ? String.valueOf(leaduser.getGroup()) : "";
                        env.put("leaduser", masker.user(leadName, leadGroup, maskSection));
                        env.put("leadgroup", masker.groupOf(leadName, leadGroup, maskSection));
                        fillEnvSection(env, sfvEvent, writer, false);
                        sayOutput(ReplacerUtils.jprintf("sfv.store.halfway", env, _bundle), writer);
                    }
                    return;
                }
            }

            //COMPLETE
            try {
                dir.getPluginMetaData(SFV_COMPLETE);
            } catch (KeyNotFoundException e) {
                // This is fine, COMPLETE not announced yet
                if (sfvStatus.isFinished()) {
                    dir.addPluginMetaData(SFV_COMPLETE, true);
                    TimerTask removeAnnounceMetadata = new SafeTimerTask() {
                        protected void safeRun() {
                            try {
                                dir.removePluginMetaData(SFV_FIRST);
                                dir.removePluginMetaData(SFV_HALFWAY);
                                dir.removePluginMetaData(SFV_COMPLETE);
                            } catch (FileNotFoundException e) {
                                // Dir gone, ignore
                            }
                        }
                    };
                    // Remove announce metadata from directory after 5s
                    _timer.schedule(removeAnnounceMetadata, 5000L);
                    AnnounceWriter writer = _config.getPathWriter("store.complete", dir);
                    if (writer != null) {
                        Collection<UploaderPosition> racers = RankUtils.userSort(SFVTools.getSFVFiles(dir, sfvEvent.getSFVData()),
                                "bytes", "high");
                        Collection<GroupPosition> groups = RankUtils.topFileGroup(SFVTools.getSFVFiles(dir, sfvEvent.getSFVData()));

                        if (!AnnounceThresholds.load().completeAllowed(racers::size)) {
                            // announce.norace=false and only one user uploaded this release
                            return;
                        }

                        fillEnvSection(env, sfvEvent, writer, false);

                        env.put("racers", Integer.toString(racers.size()));
                        env.put("groups", Integer.toString(groups.size()));
                        env.put("files", Integer.toString(sfvEvent.getSFVInfo().getSize()));
                        env.put("size", Bytes.formatBytes(SFVTools.getSFVTotalBytes(dir, sfvEvent.getSFVData())));
                        env.put("speed", Bytes.formatBytes(SFVTools.getXferspeed(dir, sfvEvent.getSFVData())) + "/s");
                        sayOutput(ReplacerUtils.jprintf("sfv.store.complete", env, _bundle), writer);

                        // Find max users/groups to announce
                        int maxUsers;
                        int maxGroups;
                        Properties props = ConfigLoader.loadPluginConfig("zipscript.conf");
                        try {
                            maxUsers = Integer.parseInt(props.getProperty("irc.sfv.maxusers", "10"));
                        } catch (NumberFormatException e2) {
                            logger.error("Non numeric irc.sfv.maxusers setting in zipscript.conf, using default");
                            maxUsers = 10;
                        }
                        try {
                            maxGroups = Integer.parseInt(props.getProperty("irc.sfv.maxgroups", "10"));
                        } catch (NumberFormatException e2) {
                            logger.error("Non numeric irc.sfv.maxgroups setting in zipscript.conf, using default");
                            maxGroups = 10;
                        }

                        // Add racer stats
                        int position = 1;

                        for (UploaderPosition stat : racers) {
                            User raceuser;

                            try {
                                raceuser = GlobalContext.getGlobalContext().getUserManager()
                                        .getUserByName(stat.getUsername());
                            } catch (NoSuchUserException e2) {
                                continue;
                            } catch (UserFileException e2) {
                                logger.warn("Error reading userfile for: {}", stat.getUsername(), e2);
                                continue;
                            }

                            Map<String, Object> raceenv = new HashMap<>(env);

                            raceenv.put("speed",
                                    Bytes.formatBytes(stat.getXferspeed()) + "/s");
                            raceenv.put("user", masker.user(stat.getUsername(), String.valueOf(raceuser.getGroup()), maskSection));
                            raceenv.put("group", masker.groupOf(stat.getUsername(), String.valueOf(raceuser.getGroup()), maskSection));
                            raceenv.put("files", "" + stat.getFiles());
                            raceenv.put("size", Bytes.formatBytes(stat.getBytes()));
                            raceenv.put("position", String.valueOf(position));
                            raceenv.put("percent",
                                    Percent.of(stat.getFiles(), sfvEvent.getSFVInfo().getSize()) + "%");
                            raceenv.put("alup",
                                    UserTransferStats.getStatsPlace("ALUP", raceuser,
                                            GlobalContext.getGlobalContext().getUserManager()));
                            raceenv.put("monthup",
                                    UserTransferStats.getStatsPlace("MONTHUP", raceuser,
                                            GlobalContext.getGlobalContext().getUserManager()));
                            raceenv.put("wkup",
                                    UserTransferStats.getStatsPlace("WKUP", raceuser,
                                            GlobalContext.getGlobalContext().getUserManager()));
                            raceenv.put("dayup",
                                    UserTransferStats.getStatsPlace("DAYUP", raceuser,
                                            GlobalContext.getGlobalContext().getUserManager()));
                            raceenv.put("aldn",
                                    UserTransferStats.getStatsPlace("ALDN", raceuser,
                                            GlobalContext.getGlobalContext().getUserManager()));
                            raceenv.put("monthdn",
                                    UserTransferStats.getStatsPlace("MONTHDN", raceuser,
                                            GlobalContext.getGlobalContext().getUserManager()));
                            raceenv.put("wkdn",
                                    UserTransferStats.getStatsPlace("WKDN", raceuser,
                                            GlobalContext.getGlobalContext().getUserManager()));
                            raceenv.put("daydn",
                                    UserTransferStats.getStatsPlace("DAYDN", raceuser,
                                            GlobalContext.getGlobalContext().getUserManager()));
                            sayOutput(ReplacerUtils.jprintf("sfv.store.complete.racer", raceenv, _bundle), writer);

                            position++;
                            if (position > maxUsers) {
                                break;
                            }
                        }

                        //add groups stats
                        position = 1;

                        sayOutput(ReplacerUtils.jprintf("sfv.store.complete.group.header", env, _bundle), writer);
                        for (GroupPosition stat : groups) {
                            Map<String, Object> raceenv = new HashMap<>(env);

                            raceenv.put("group", masker.group(stat.getGroupname(), maskSection));
                            raceenv.put("position", String.valueOf(position));
                            raceenv.put("size", Bytes.formatBytes(stat.getBytes()));
                            raceenv.put("files", Integer.toString(stat.getFiles()));
                            raceenv.put("percent",
                                    Percent.of(stat.getFiles(), sfvEvent.getSFVInfo().getSize()) + "%");
                            raceenv.put("speed",
                                    Bytes.formatBytes(stat.getXferspeed()) + "/s");

                            sayOutput(ReplacerUtils.jprintf("sfv.store.complete.group", raceenv, _bundle), writer);

                            position++;
                            if (position > maxGroups) {
                                break;
                            }
                        }
                    }
                }
            }
        } catch (NoAvailableSlaveException | SlaveUnavailableException e) {
            // Slave with sfv is offline
            logger.debug("Slave with SFV for {} is offline, skipping race announce", dir.getPath());
        } catch (FileNotFoundException e) {
            // SFV deleted?
            logger.debug("SFV in {} was deleted, skipping race announce", dir.getPath());
        } catch (IOException e) {
            // SFV not readable
            logger.warn("Unable to read SFV in {}, skipping race announce", dir.getPath(), e);
        }
    }

    private int countRacers(DirectoryHandle dir, SFVMemberTransferEvent sfvEvent) {
        try {
            return RankUtils.userSort(SFVTools.getSFVFiles(dir, sfvEvent.getSFVData()), "bytes", "high").size();
        } catch (IOException | NoAvailableSlaveException | SlaveUnavailableException e) {
            logger.debug("Unable to count racers in {}", dir.getPath(), e);
            return 0;
        }
    }

    private void outputSFVUpdate(SFVMemberTransferEvent sfvEvent) {
        UpdateThrottle.Settings settings = UpdateThrottle.Settings.fromProperties(
                ConfigLoader.loadPluginConfig("zipscript.conf"));
        if (!settings.isEnabled()) {
            return;
        }
        DirectoryHandle dir = sfvEvent.getDirectory();
        int total = sfvEvent.getSFVInfo().getSize();
        int present = sfvEvent.getSFVStatus().getPresent();
        // FIRST covers the first file, COMPLETE the last one
        if (present < 2 || total < 2) {
            return;
        }
        AnnounceWriter writer = _config.getPathWriter("store.update", dir);
        if (writer == null || !TypeAwareBundle.hasThemeKey(_bundle, "sfv.store.update")
                || !_updateThrottle.isDue(settings, dir.getPath(), present, total, System.currentTimeMillis())) {
            return;
        }
        try {
            Map<String, Object> env = new HashMap<>(SiteBot.GLOBAL_ENV);
            fillEnvSection(env, sfvEvent, writer, true);
            env.put("files", Integer.toString(total));
            env.put("filesdone", Integer.toString(present));
            env.put("filesleft", Integer.toString(sfvEvent.getSFVStatus().getMissing()));
            env.put("percentdone", Percent.of(present, total) + "%");
            env.put("racespeed", Bytes.formatBytes(SFVTools.getXferspeed(dir, sfvEvent.getSFVData())) + "/s");

            Collection<UploaderPosition> uploaders = RankUtils.userSort(
                    SFVTools.getSFVFiles(dir, sfvEvent.getSFVData()), "bytes", "high");
            if (uploaders.isEmpty()) {
                return;
            }
            UploaderPosition stat = uploaders.iterator().next();
            env.put("leadspeed", Bytes.formatBytes(stat.getXferspeed()) + "/s");
            env.put("leadfiles", Integer.toString(stat.getFiles()));
            env.put("leadsize", Bytes.formatBytes(stat.getBytes()));
            env.put("leadpercent", Percent.of(stat.getFiles(), total) + "%");
            User leaduser = null;
            try {
                leaduser = GlobalContext.getGlobalContext().getUserManager().getUserByName(stat.getUsername());
            } catch (NoSuchUserException | UserFileException e) {
                logger.warn("Unable to look up race leader {}", stat.getUsername(), e);
            }
            String leadName = leaduser != null ? leaduser.getName() : stat.getUsername();
            String leadGroup = leaduser != null ? String.valueOf(leaduser.getGroup()) : "";
            RaceNameMasker masker = RaceNameMasker.load();
            String maskSection = RaceNameMasker.sectionOf(dir);
            env.put("leaduser", masker.user(leadName, leadGroup, maskSection));
            env.put("leadgroup", masker.groupOf(leadName, leadGroup, maskSection));
            _updateThrottle.markAnnounced(dir.getPath(), present, total, System.currentTimeMillis());
            sayOutput(ReplacerUtils.jprintf("sfv.store.update", env, _bundle), writer);
        } catch (NoAvailableSlaveException | SlaveUnavailableException e) {
            logger.debug("Slave with SFV for {} is offline, skipping update announce", dir.getPath());
        } catch (FileNotFoundException e) {
            logger.debug("SFV in {} was deleted, skipping update announce", dir.getPath());
        } catch (IOException e) {
            logger.warn("Unable to read SFV in {}, skipping update announce", dir.getPath(), e);
        }
    }

    private void fillEnvSection(Map<String, Object> env,
                                DirectoryFtpEvent direvent, AnnounceWriter writer, boolean isFile) {
        DirectoryHandle dir = direvent.getDirectory();
        String uname = direvent.getUser().getName();
        String ugroup = String.valueOf(direvent.getUser().getGroup());
        if (direvent instanceof TransferEvent) {
            // race output, user and group may be hidden
            RaceNameMasker masker = RaceNameMasker.load();
            String maskSection = RaceNameMasker.sectionOf(dir);
            env.put("user", masker.user(uname, ugroup, maskSection));
            env.put("group", masker.groupOf(uname, ugroup, maskSection));
        } else {
            env.put("user", uname);
            env.put("group", ugroup);
        }
        env.put("section", writer.getSectionName(dir));
        env.put("sectioncolor", GlobalContext.getGlobalContext().getSectionManager().lookup(dir).getColor());
        env.put("path", writer.getPath(dir));

        TransferEvent event;

        if (direvent instanceof TransferEvent) {
            event = (TransferEvent) direvent;
        } else {
            return;
        }
        InodeHandle inode;
        if (isFile) {
            inode = event.getTransferFile();
        } else {
            inode = event.getDirectory();
        }
        long starttime;
        try {
            try {
                FileHandle oldestFile = FileUtils.getOldestFile(dir);
                starttime = oldestFile.lastModified();
            } catch (NoSuchElementException e) {
                starttime = dir.lastModified();
            }
            env.put("size", Bytes.formatBytes(dir.getSize()));
            env.put("file", inode.getName());
            long xferSpeed = 0L;
            if (isFile) {
                FileHandle file = (FileHandle) inode;
                if (file.getXfertime() > 0) {
                    xferSpeed = file.getSize() / file.getXfertime();
                }
            }
            env.put("speed", Bytes.formatBytes(xferSpeed * 1000) + "/s");
            long elapsed = event.getTime() - starttime;
            env.put("secondstocomplete", Time.formatTime(elapsed));
            long elapsedSeconds = elapsed / 1000;
            env.put("averagespeed",
                    (elapsedSeconds == 0) ? "n/a"
                            : (Bytes.formatBytes(
                            inode.getSize() / elapsedSeconds) + "/s"));
            ZipscriptVFSDataSFV sfvData = new ZipscriptVFSDataSFV(dir);

            SFVInfo sfvinfo;
            int totalsfv = 0;
            int totalfiles = 0;
            long totalbytes = 0;
            long totalxfertime = 0;

            try {
                sfvinfo = sfvData.getSFVInfo();
                totalsfv += 1;
                totalfiles += sfvinfo.getSize();
                totalbytes += SFVTools.getSFVTotalBytes(dir, sfvData);
                totalxfertime += SFVTools.getSFVTotalXfertime(dir, sfvData);
            } catch (Exception e1) {
                // Failed to get sfv data, safe to continue, that data
                // will just not be available
                logger.debug("Unable to get SFV totals for {}", dir.getPath(), e1);
            }
            if (totalsfv > 0) {
                env.put("totalfiles", "" + totalfiles);
                env.put("totalsize", Bytes.formatBytes(totalbytes));

                if (totalxfertime > 0) {
                    env.put("totalspeed", Bytes.formatBytes((totalbytes / totalxfertime) * 1000));
                } else {
                    env.put("totalspeed", Bytes.formatBytes(0));
                }
            } else {
                env.put("totalfiles", "" + 0);
                env.put("totalsize", Bytes.formatBytes(0));
                env.put("totalspeed", Bytes.formatBytes(0));

                logger.warn("Couldn't get SFV file in announce");
            }
        } catch (FileNotFoundException e1) {
            // The directory or file no longer exists, just fail out of the method
        }
    }
}
