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
package org.drftpd.zipscript.master.files;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.util.GroupPosition;
import org.drftpd.master.util.RankUtils;
import org.drftpd.master.util.UploaderPosition;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.ListUtils;
import org.drftpd.slave.exceptions.FileExistsException;
import org.drftpd.zipscript.common.sfv.AsyncResponseSFVInfo;
import org.drftpd.zipscript.master.RaceNameMasker;
import org.drftpd.zipscript.master.sfv.SFVTools;
import org.drftpd.zipscript.master.sfv.ZipscriptIssuer;
import org.drftpd.zipscript.master.sfv.event.SFVMemberTransferEvent;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Creates the optional files of a release when its last file listed in the .sfv arrives: a playlist
 * (m3u.create.enabled) and the race stats (racestats.file.enabled). Existing files are never replaced.
 */
public class ReleaseFileCreator implements PluginInterface {

    private static final Logger logger = LogManager.getLogger(ReleaseFileCreator.class);

    private static final String DEFAULT_STATS_NAME = "race-stats.txt";

    private ExecutorService _executor;

    @Override
    public void startPlugin() {
        // One thread: the slave writes don't hold up other events, and a release completed twice at the
        // same time (its last two files arriving together) finds the files of the first run
        _executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Zipscript release files");
            t.setDaemon(true);
            return t;
        });
        AnnotationProcessor.process(this);
    }

    @Override
    public void stopPlugin(String reason) {
        AnnotationProcessor.unprocess(this);
        if (_executor != null) {
            _executor.shutdown();
        }
    }

    @EventSubscriber
    public void onSFVMemberTransferEvent(SFVMemberTransferEvent event) {
        if (event.getSFVInfo().getSize() <= 0 || !event.getSFVStatus().isFinished()) {
            return;
        }
        Properties cfg = ConfigLoader.loadPluginConfig("zipscript.conf");
        if (!enabled(cfg, "m3u.create.enabled") && !enabled(cfg, "racestats.file.enabled")) {
            return;
        }
        try {
            _executor.execute(() -> createFiles(event, cfg));
        } catch (RejectedExecutionException e) {
            logger.debug("Stopping, not creating the files of {}", event.getDirectory().getPath());
        }
    }

    private static boolean enabled(Properties cfg, String key) {
        return cfg.getProperty(key, "false").trim().equalsIgnoreCase("true");
    }

    private void createFiles(SFVMemberTransferEvent event, Properties cfg) {
        DirectoryHandle dir = event.getDirectory();
        try {
            Collection<FileHandle> releaseFiles = SFVTools.getSFVFiles(dir, event.getSFVData());
            if (enabled(cfg, "m3u.create.enabled")) {
                createPlaylist(event, releaseFiles);
            }
            if (enabled(cfg, "racestats.file.enabled")) {
                createRaceStats(event, releaseFiles, cfg.getProperty("racestats.file.name", DEFAULT_STATS_NAME).trim());
            }
        } catch (FileNotFoundException e) {
            logger.debug("{} was changed or deleted, not creating its files", dir.getPath(), e);
        } catch (NoAvailableSlaveException | SlaveUnavailableException | IOException | RuntimeException e) {
            logger.warn("Unable to create the files of {}", dir.getPath(), e);
        }
    }

    private void createPlaylist(SFVMemberTransferEvent event, Collection<FileHandle> releaseFiles)
            throws IOException, NoAvailableSlaveException, SlaveUnavailableException {
        List<String> dirNames = new ArrayList<>();
        List<String> releaseNames = new ArrayList<>();
        for (FileHandle file : event.getDirectory().getFilesUnchecked()) {
            dirNames.add(file.getName());
            // the names of the files as uploaded, their case can differ in the .sfv
            if (releaseFiles.contains(file)) {
                releaseNames.add(file.getName());
            }
        }
        String name = Playlist.fileName(event.getSFVInfo().getSFVFileName(), dirNames);
        String content = Playlist.content(releaseNames);
        if (name != null && content != null) {
            createFile(event, name, content);
        }
    }

    private void createRaceStats(SFVMemberTransferEvent event, Collection<FileHandle> releaseFiles, String name)
            throws IOException, NoAvailableSlaveException, SlaveUnavailableException {
        if (!isValidStatsName(name)) {
            logger.error("Invalid racestats.file.name '{}' in zipscript.conf, no race stats file created", name);
            return;
        }
        DirectoryHandle dir = event.getDirectory();
        RaceNameMasker masker = RaceNameMasker.load();
        String section = RaceNameMasker.sectionOf(dir);
        List<RaceStatsText.Position> users = new ArrayList<>();
        for (UploaderPosition p : RankUtils.userSort(releaseFiles, "bytes", "high")) {
            String user = p.getUsername();
            String group;
            try {
                group = String.valueOf(GlobalContext.getGlobalContext().getUserManager().getUserByName(user).getGroup());
            } catch (NoSuchUserException | UserFileException e) {
                // Not listed, as in the other race stats: without the group we can't tell if the user is hidden
                logger.debug("Unable to look up racer {}", user, e);
                continue;
            }
            users.add(new RaceStatsText.Position(masker.user(user, group, section) + "/"
                    + masker.groupOf(user, group, section), p.getFiles(), p.getBytes(), p.getXferspeed()));
        }
        List<RaceStatsText.Position> groups = new ArrayList<>();
        for (GroupPosition p : RankUtils.topFileGroup(releaseFiles)) {
            groups.add(new RaceStatsText.Position(masker.group(p.getGroupname(), section), p.getFiles(),
                    p.getBytes(), p.getXferspeed()));
        }
        RaceStatsText.Position total = new RaceStatsText.Position("", releaseFiles.size(),
                SFVTools.getSFVTotalBytes(dir, event.getSFVData()), SFVTools.getXferspeed(dir, event.getSFVData()));
        createFile(event, name, RaceStatsText.format(dir.getName(), users, groups, total));
    }

    static boolean isValidStatsName(String name) {
        return !name.isEmpty() && ListUtils.isLegalFileName(name) && !name.toLowerCase(Locale.ROOT).endsWith(".sfv");
    }

    /**
     * Writes a new file on a slave that has the file which completed the release, then adds it to the VFS. It
     * belongs to the user who completed the release, who can so delete it with the rest of the release.
     */
    private void createFile(SFVMemberTransferEvent event, String name, String content)
            throws IOException, NoAvailableSlaveException, SlaveUnavailableException {
        DirectoryHandle dir = event.getDirectory();
        FileHandle newFile = dir.getNonExistentFileHandle(name);
        if (newFile.exists()) {
            logger.debug("{} already exists", newFile.getPath());
            return;
        }
        RemoteSlave rslave = event.getTransferFile().getASlaveForFunction();
        ZipscriptIssuer issuer = (ZipscriptIssuer) GlobalContext.getGlobalContext().getSlaveManager()
                .getProtocolCentral().getIssuerForClass(ZipscriptIssuer.class);
        long generation = rslave.getConnectionGeneration();
        String index = issuer.issueWriteFileToSlave(rslave, newFile.getPath(), content);
        long checksum;
        try {
            checksum = ((AsyncResponseSFVInfo) rslave.fetchResponseKeepOnline(index, generation)).getSFV().getChecksum();
        } catch (RemoteIOException e) {
            throw new IOException("Slave " + rslave.getName() + " could not write " + newFile.getPath(), e.getCause());
        }
        User user = event.getUser();
        try {
            FileHandle file = dir.createFileUnchecked(name, user.getName(), user.getGroup().getName(), rslave);
            file.setSize(content.getBytes(StandardCharsets.UTF_8).length);
            file.setCheckSum(checksum);
            file.setXfertime(1);
            logger.debug("Created {}", newFile.getPath());
        } catch (FileExistsException e) {
            // Uploaded meanwhile, or found by a remerge: it is in the VFS already
            logger.debug("{} already exists", newFile.getPath());
        } catch (FileNotFoundException e) {
            // The directory is gone from the VFS, don't leave the file behind on the slave
            rslave.simpleDelete(newFile.getPath());
            throw e;
        }
    }
}
