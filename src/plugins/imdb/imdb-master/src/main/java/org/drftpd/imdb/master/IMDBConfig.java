/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.imdb.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.imdb.common.IMDBInfo;
import org.drftpd.imdb.master.search.ImdbNameSearch;
import org.drftpd.imdb.master.search.ImdbSearchSource;
import org.drftpd.imdb.master.search.MatchScorer;
import org.drftpd.imdb.master.search.OmdbDetails;
import org.drftpd.imdb.master.search.OmdbSource;
import org.drftpd.imdb.master.search.ReleaseNameParser;
import org.drftpd.imdb.master.search.SearchCache;
import org.drftpd.imdb.master.search.SearchConfig;
import org.drftpd.imdb.master.search.SearchRateLimiter;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.event.ReloadEvent;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.event.VirtualFileSystemInodeCreatedEvent;

import java.io.FileNotFoundException;
import java.time.Year;
import java.util.ArrayList;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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

    private final IMDBThread _imdbThread = new IMDBThread();
    private final IMDBWorkQueue _parseQueue = new IMDBWorkQueue();
    private volatile SearchConfig _searchConfig = SearchConfig.disabled();
    private volatile ImdbNameSearch _nameSearch;
    private volatile OmdbDetails _omdbDetails;
    private volatile ImdbNameSearch _titleSearch;
    private final AtomicBoolean _scrapeBlockedWarned = new AtomicBoolean();

    private IMDBConfig() {
        // Subscribe to events
        AnnotationProcessor.process(this);
        loadConfig();
        _imdbThread.start();
    }

    /**
     * Tests only: an instance built from the given settings, without event subscription or worker
     * thread, that {@link #getInstance()} returns from now on.
     */
    public static IMDBConfig createForTesting(Properties cfg) {
        IMDBConfig config = new IMDBConfig(cfg);
        ourInstance = config;
        return config;
    }

    private IMDBConfig(Properties cfg) {
        loadConfig(cfg);
    }

    public static IMDBConfig getInstance() {
        if (ourInstance == null)
            // it's ok, we can call this constructor
            ourInstance = new IMDBConfig();
        return ourInstance;
    }

    private void loadConfig() {
        loadConfig(ConfigLoader.loadPluginConfig("imdb.conf"));
    }

    private void loadConfig(Properties cfg) {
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
        loadSearchConfig(cfg);
    }

    private void loadSearchConfig(Properties cfg) {
        SearchConfig searchConfig = SearchConfig.parse(cfg, msg -> logger.warn("imdb.conf: {}", msg));
        OmdbDetails omdbDetails = OmdbDetails.fromConfig(cfg, msg -> logger.warn("imdb.conf: {}", msg));
        ImdbNameSearch nameSearch = null;
        if (searchConfig.isEnabled()) {
            ImdbSearchSource source = searchConfig.createSource(searchConfig.createFetcher());
            nameSearch = new ImdbNameSearch(
                    new ReleaseNameParser(searchConfig.getTags(), _filters, Year.now().getValue() + 1),
                    new MatchScorer(searchConfig.getMinScore(), searchConfig.acceptWithoutYear(),
                            searchConfig.allowTvMovie()),
                    source,
                    new SearchCache(TimeUnit.DAYS.toMillis(searchConfig.getCacheDays()),
                            TimeUnit.MINUTES.toMillis(searchConfig.getFailedCacheMinutes()), System::currentTimeMillis),
                    nameSearchLimiter(source, omdbDetails, searchConfig.getMaxPerMinute()));
            logger.info("IMDB name search enabled: {}", searchConfig);
            if (source != null && "suggest".equals(source.name())) {
                logger.info("IMDB name search uses the undocumented IMDb suggestion endpoint; "
                        + "check IMDb's conditions of use before relying on it");
            }
        }
        _searchConfig = searchConfig;
        _nameSearch = nameSearch;

        ImdbNameSearch titleSearch = nameSearch;
        if (omdbDetails != null) {
            logger.info("IMDB details come from OMDb (www.omdbapi.com)");
            if (titleSearch == null) {
                // SITE IMDB / !imdb can search with the OMDb key even when search.enabled is off
                titleSearch = omdbDetails.createTitleSearch(_filters, Year.now().getValue() + 1);
            }
        } else {
            logger.info("No OMDb key ({}) set, IMDB details are scraped from imdb.com, which IMDb may block",
                    OmdbDetails.KEY);
        }
        _omdbDetails = omdbDetails;
        _titleSearch = titleSearch;
        _scrapeBlockedWarned.set(false);
    }

    /**
     * The limiter of the name search. When both the name search and the OMDb details use OMDb they get
     * the same instance, so search.max_per_minute is one budget for all OMDb requests; another source
     * (TMDb, suggest) has a budget of its own, as it is a different service.
     */
    static SearchRateLimiter nameSearchLimiter(ImdbSearchSource source, OmdbDetails omdbDetails, int maxPerMinute) {
        if (omdbDetails != null && source != null && OmdbSource.NAME.equals(source.name())) {
            return omdbDetails.limiter();
        }
        return new SearchRateLimiter(maxPerMinute, System::currentTimeMillis);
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

    public IMDBQueueItem getItemToProcess() {
        return _parseQueue.poll();
    }

    public IMDBWorkQueue getQueue() {
        return _parseQueue;
    }

    public int getQueueSize() {
        return _parseQueue.size();
    }

    public void addDirToProcessQueue(DirectoryHandle dir) {
        addToQueue(new IMDBQueueItem(dir, IMDBQueueItem.Kind.NFO, false));
    }

    /**
     * Queues an item (again), unless the same work is already queued; see {@link IMDBWorkQueue}.
     */
    public void addToQueue(IMDBQueueItem item) {
        _parseQueue.add(item);
    }

    public SearchConfig getSearchConfig() {
        return _searchConfig;
    }

    /**
     * @return the name search, or null when search.enabled is not true (or the search config is invalid)
     */
    public ImdbNameSearch getNameSearch() {
        return _nameSearch;
    }

    /**
     * @return the OMDb details source (omdb.apikey, else search.omdb.apikey), or null when no key is set
     */
    public OmdbDetails getOmdbDetails() {
        return _omdbDetails;
    }

    /**
     * @return the search used by SITE IMDB / !imdb: the name search when search.enabled is on, else an
     * OMDb title search when an OMDb key is set, else null
     */
    public ImdbNameSearch getTitleSearch() {
        return _titleSearch;
    }

    /**
     * @return true the first time it is called after a (re)load, so a blocked imdb.com scrape is
     * logged once per reload
     */
    public boolean firstScrapeBlocked() {
        return _scrapeBlockedWarned.compareAndSet(false, true);
    }

    /**
     * Queues a search by directory name if the search is enabled, the directory is in a race section,
     * is not excluded, looks like a movie release and has no IMDB data yet.
     *
     * @return true if a search was queued
     */
    public boolean queueNameSearch(DirectoryHandle dir, boolean announce) {
        ImdbNameSearch nameSearch = _nameSearch;
        if (nameSearch == null) {
            return false;
        }
        SectionInterface sec = GlobalContext.getGlobalContext().getSectionManager().lookup(dir);
        if (!IMDBUtils.containSection(sec, getRaceSections())) {
            return false;
        }
        String name = dir.getName();
        if (name.matches(getExclude()) || !IMDBUtils.isRelease(name) || nameSearch.parse(name).isEmpty()) {
            return false;
        }
        try {
            dir.getPluginMetaData(IMDBInfo.IMDBINFO);
            // Already has IMDB data
            return false;
        } catch (FileNotFoundException e) {
            return false;
        } catch (KeyNotFoundException e) {
            // No data yet: search
        }
        logger.debug("Dir added to process queue for IMDB name search: {}", dir.getPath());
        addToQueue(new IMDBQueueItem(dir, IMDBQueueItem.Kind.SEARCH, announce));
        return true;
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

        queueNfo(event.getInode().getName(), event.getInode().getParent());
    }

    /**
     * Queues the directory of an NFO to be read, if the directory is in a race section and not excluded.
     * Called when the file is created, which for an upload is before its data arrives, and again when
     * the upload is done: the first read may have found an empty file.
     *
     * @param name      the name of the file, ignored unless it is an NFO
     * @param parentDir the directory of the file
     */
    public void queueNfo(String name, DirectoryHandle parentDir) {
        String fileName = name.toLowerCase();
        if (!fileName.endsWith(".nfo") || fileName.endsWith("imdb.nfo")) return;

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
