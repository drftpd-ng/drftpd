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
package org.drftpd.imdb.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.bushe.swing.event.annotation.EventSubscriber;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.event.VirtualFileSystemInodeCreatedEvent;

import java.util.ArrayList;
import java.util.Properties;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * @author scitz0
 */
public class IMDBConfig {
    private static final Logger logger = LogManager.getLogger(IMDBConfig.class);
    private static IMDBConfig ourInstance;
    private final ArrayList<SectionInterface> _rSections = new ArrayList<>();
    private final ArrayList<SectionInterface> _sSDSections = new ArrayList<>();
    private final ArrayList<SectionInterface> _sHDSections = new ArrayList<>();
    private int _startDelay, _endDelay;
    private String _exclude;
    private final ArrayList<String> _filters = new ArrayList<>();
    private boolean _bar_enabled, _bar_directory, _sRelease;
    private String _baseUrl;
    private volatile OmdbDetails _omdbDetails;
    private final OncePerReload _scrapeBlockedWarning = new OncePerReload();

    private final IMDBThread _imdbThread = new IMDBThread();
    private final ConcurrentLinkedQueue<DirectoryHandle> _parseQueue = new ConcurrentLinkedQueue<>();

    private IMDBConfig() {
        // Subscribe to events
        AnnotationProcessor.process(this);
        loadConfig();
        _imdbThread.start();
    }

    public static IMDBConfig getInstance() {
        if (ourInstance == null)
            // it's ok, we can call this constructor
            ourInstance = new IMDBConfig();
        return ourInstance;
    }

    private void loadConfig() {
        Properties cfg = ConfigLoader.loadPluginConfig("imdb.conf");
        addSectionsFromConf(cfg, "race.section.", _rSections);
        addSectionsFromConf(cfg, "search.sd.section.", _sSDSections);
        addSectionsFromConf(cfg, "search.hd.section.", _sHDSections);
        _sRelease = cfg.getProperty("search.release", "false").equalsIgnoreCase("true");
        _exclude = cfg.getProperty("exclude", "");
        _baseUrl = cfg.getProperty("url.base", "https://imdb.com").trim();
        _startDelay = Integer.parseInt(cfg.getProperty("delay.start", "5"));
        _endDelay = Integer.parseInt(cfg.getProperty("delay.end", "10"));
        if (_startDelay >= _endDelay) {
            logger.warn("Start delay >= End delay, setting default values 5-10");
            _startDelay = 5;
            _endDelay = 10;
        }
        _filters.clear();
        for (int i = 1; ; i++) {
            String filter = cfg.getProperty("filter." + i);
            if (filter == null) break;
            _filters.add(filter);
        }
        _bar_enabled = cfg.getProperty("imdbbar.enabled", "true").equalsIgnoreCase("true");
        _bar_directory = cfg.getProperty("imdbbar.directory", "true").equalsIgnoreCase("true");

        // IMDb answers scripts with a bot challenge (HTTP 202, empty page): details come from OMDb when a key is set
        OmdbDetails omdbDetails = OmdbDetails.fromConfig(cfg, msg -> logger.warn("imdb.conf: {}", msg));
        if (omdbDetails != null) {
            logger.info("IMDB details and SITE IMDB searches use OMDb (www.omdbapi.com)");
        } else {
            logger.info("No {} set in imdb.conf: IMDB details are scraped from imdb.com, which IMDb may block, "
                    + "and SITE IMDB cannot search", OmdbDetails.KEY);
        }
        _omdbDetails = omdbDetails;
        _scrapeBlockedWarning.reset();
    }

    private void addSectionsFromConf(Properties cfg, String prop, ArrayList<SectionInterface> sections) {
        sections.clear();
        for (int i = 1; ; i++) {
            String section = cfg.getProperty(prop + i);
            if (section == null) break;
            SectionInterface sec = GlobalContext.getGlobalContext().getSectionManager().getSection(section);
            if (!sec.getBaseDirectory().getPath().equals(GlobalContext.getGlobalContext().getRoot().getPath())) {
                sections.add(sec);
            }
        }
    }

    public ArrayList<SectionInterface> getRaceSections() {
        return _rSections;
    }

    public ArrayList<SectionInterface> getSDSections() {
        return _sSDSections;
    }

    public ArrayList<SectionInterface> getHDSections() {
        return _sHDSections;
    }

    public boolean searchRelease() {
        return _sRelease;
    }

    public String getBaseUrl() {
        return _baseUrl;
    }

    /**
     * @return the OMDb source when omdb.apikey is set (and valid), else null
     */
    public OmdbDetails getOmdbDetails() {
        return _omdbDetails;
    }

    /**
     * @return the flag that limits the "imdb.com blocked the scrape" warning to once per reload
     */
    OncePerReload getScrapeBlockedWarning() {
        return _scrapeBlockedWarning;
    }

    public String getExclude() {
        return _exclude;
    }

    public int getStartDelay() {
        return _startDelay;
    }

    public int getEndDelay() {
        return _endDelay;
    }

    public ArrayList<String> getFilters() {
        return _filters;
    }

    public boolean barEnabled() {
        return _bar_enabled;
    }

    public boolean barAsDirectory() {
        return _bar_directory;
    }

    public IMDBThread getIMDBThread() {
        return _imdbThread;
    }

    public DirectoryHandle getDirToProcess() {
        return _parseQueue.poll();
    }

    public int getQueueSize() {
        return _parseQueue.size();
    }

    public void addDirToProcessQueue(DirectoryHandle dir) {
        _parseQueue.add(dir);
    }

    /**
     * Method called whenever an inode is created.
     * Spawns a {@link IMDBThread} if all criteria are met to not stall running thread
     * while getting the info from IMDB.
     * Depends on {@link VirtualFileSystemInodeCreatedEvent} {@code type} property.
     *
     * @param event
     */
    @EventSubscriber
    public void inodeCreated(VirtualFileSystemInodeCreatedEvent event) {
        if (!event.getInode().isFile()) return;

        String fileName = event.getInode().getName().toLowerCase();
        if (!fileName.endsWith(".nfo") || fileName.endsWith("imdb.nfo")) return;

        DirectoryHandle parentDir = event.getInode().getParent();

        SectionInterface sec = GlobalContext.getGlobalContext().getSectionManager().lookup(parentDir);
        if (!IMDBUtils.containSection(sec, getRaceSections())) return;

        if (parentDir.getName().matches(getExclude())) return;

        logger.debug("Dir added to process queue for IMDB data: {}", parentDir.getPath());

        // Add dir to process queue
        addDirToProcessQueue(parentDir);
    }

    @EventSubscriber
    public void onReloadEvent(ReloadEvent event) {
        logger.info("Received reload event, reloading");
        loadConfig();
    }
}
