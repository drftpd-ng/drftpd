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
package org.drftpd.autonuke.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.autonuke.master.event.AutoNukeEvent;
import org.drftpd.common.util.PropertyHelper;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.conf.DatedSection;
import org.drftpd.master.util.SimpleDatePattern;
import org.drftpd.master.vfs.DirectoryHandle;

import java.io.FileNotFoundException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Properties;

/**
 * @author scitz0
 */
public abstract class Config {
    private static final Logger logger = LogManager.getLogger(Config.class);
    private final int _nuke_mult;
    private final long _min_age;
    private final long _max_age;
    private final long _nuke_delay;
    private final String _irc;
    private final String _nuke_reason;
    private final String _sub_directories;
    private final String _dated_format;
    private ArrayList<SectionInterface> _sections;
    private HashMap<String, Integer> _dated;
    private final boolean _debug;

    public Config(int i, Properties p) {
        // Sections
        if (_sections == null) {
            _sections = new ArrayList<>();
        } else {
            _sections.clear();
        }
        if (PropertyHelper.getProperty(p, i + ".section", "*").equals("*")) {
            for (SectionInterface si : GlobalContext.getGlobalContext().getSectionManager().getSections()) {
                // Don't add excluded
                if (!AutoNukeSettings.getSettings().getExcludedSections().contains(si)) _sections.add(si);
            }
        } else {
            for (String sec : PropertyHelper.getProperty(p, i + ".section").split(",")) {
                SectionInterface si = GlobalContext.getGlobalContext().getSectionManager().getSection(sec);
                if (!si.getName().equals("")) {
                    // Don't add excluded, they shouldn't be defining it anyway
                    if (!AutoNukeSettings.getSettings().getExcludedSections().contains(si)) _sections.add(si);
                }
            }
        }

        // Dated sections
        if (_dated == null) {
            _dated = new HashMap<>();
        } else {
            _dated.clear();
        }
        String getDated = PropertyHelper.getProperty(p, i + ".dated", "");
        if (!getDated.equals("")) {
            for (String datedItem : getDated.split(",")) {
                String[] setting = datedItem.split(":");
                _dated.put(setting[0], Integer.parseInt(setting[1]));
            }
        }

        // Other
        _irc = PropertyHelper.getProperty(p, i + ".irc", "");
        _nuke_reason = PropertyHelper.getProperty(p, i + ".nuke.reason", "autonuke");
        _sub_directories = PropertyHelper.getProperty(p, i + ".subdirs", "");
        _dated_format = PropertyHelper.getProperty(p, i + ".dated.format", "MMdd");
        _min_age = Long.parseLong(PropertyHelper.getProperty(p, i + ".minage", "120")) * 60000;
        _max_age = Long.parseLong(PropertyHelper.getProperty(p, i + ".maxage", "20160")) * 60000;
        _nuke_delay = Long.parseLong(PropertyHelper.getProperty(p, i + ".nuke.delay", "720")) * 60000;
        _nuke_mult = Integer.parseInt(PropertyHelper.getProperty(p, i + ".nuke.mult", "1"));
        _debug = PropertyHelper.getProperty(p, i + ".debug", "false").equalsIgnoreCase("true");
    }

    /**
     * Method to handle the current directory/subdirectory being scanned.
     *
     * @param configData data to be returned
     * @param dir        Directory currently being handled
     * @return true if dir has been processed by this config, else false
     */
    public boolean handleDirectory(ConfigData configData, DirectoryHandle dir) {
        if (!appliesTo(dir)) {
            return true;
        }
        try {
            if (isTooOld(dir)) {
                return true;
            }
            if (System.currentTimeMillis() > dir.lastModified() + _min_age) {
                // Dir is old enough to be nuked if it matches a NukeConfig
                // Lets check the dir
                checkDirectory(configData, dir);
                if (configData.getNukeItem() != null) {
                    // Add nuke if not in queue already
                    // Dont announce if dir has passed nuke delay, will get nuked directly anyway
                    if (DirsToNuke.getDirsToNuke().add(configData.getNukeItem()) && (System.currentTimeMillis() < configData.getNukeItem().getTime())) {
                        GlobalContext.getEventService().publishAsync(new AutoNukeEvent(configData.getNukeItem(), _irc, configData.getReturnData()));
                    }
                }
                return true;
            }
        } catch (FileNotFoundException e) {
            logger.warn("", e);
            return true;
        }
        return false;
    }

    /** @return whether x.section and x.dated include this directory */
    protected boolean appliesTo(DirectoryHandle dir) {
        SectionInterface section = GlobalContext.getGlobalContext().getSectionManager().lookup(dir);
        if (!_sections.contains(section)) {
            return false;
        }
        if (section instanceof DatedSection) {
            if (_dated.containsKey(section.getName())) {
                int days_back = _dated.get(section.getName());
                if (days_back > 0) {
                    SimpleDatePattern smf = SimpleDatePattern.of(_dated_format);
                    Instant date = Instant.now();
                    boolean datedDirValid = false;
                    for (int i = days_back; i > 0; i--) {
                        if (dir.getParent().getName().equals(smf.format(date))) {
                            // Dated dir valid, set true and break
                            datedDirValid = true;
                        }
                        date = date.minus(1, ChronoUnit.DAYS);
                    }
                    if (!datedDirValid) {
                        // Dated day not valid, skip check
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** @return whether x.maxage is over: the directory is not checked any more */
    protected boolean isTooOld(DirectoryHandle dir) throws FileNotFoundException {
        return System.currentTimeMillis() > dir.lastModified() + _max_age;
    }

    /**
     * A plugin can bring a type that only looks at the directories that plugin hands over (with
     * {@link DirsToCheck#handOver}), and that alone decides about them: other types never see them, and right before the
     * nuke only this type is asked again, with its section, dated and maxage.
     *
     * @return false for the types that look at every new directory. Before the nuke all of these are asked again,
     * whatever their sections and delays, and the first one that finds something names the reason
     */
    public boolean isHandOverOnly() {
        return false;
    }

    /**
     * Asks this type again right before the nuke.
     *
     * @param item the item whose time has come
     * @return the item as it is now. Its time stays, whatever changed in the directory, or an uploader could postpone
     * the nuke for ever. Only another directory with the same name, made later, gets the time of a new item. Null if it
     * is not nuked
     */
    NukeItem checkAgain(NukeItem item, DirectoryHandle dir) {
        try {
            if (!appliesTo(dir) || isTooOld(dir)) {
                return null;
            }
            ConfigData data = new ConfigData();
            checkDirectory(data, dir);
            NukeItem now = data.getNukeItem();
            if (now == null) {
                return null;
            }
            return now.dueAt(now.isNewerDirThan(item)
                    ? Math.max(now.getTime(), dir.lastModified() + _min_age + 1) : item.getTime());
        } catch (FileNotFoundException e) {
            logger.debug("{} is gone", dir.getPath(), e);
            return null;
        }
    }

    public void checkDirectory(ConfigData configData, DirectoryHandle dir) {
        handleDirectory(configData, dir, false);
        if (configData.getNukeItem() == null) {
            // Dir ok, check subdirs
            try {
                for (DirectoryHandle subDir : dir.getDirectoriesUnchecked()) {
                    if (subDir.getName().matches(_sub_directories)) {
                        handleDirectory(configData, subDir, true);
                        if (configData.getNukeItem() != null) {
                            // Break and nuke dir!
                            break;
                        }
                    }
                }
            } catch (FileNotFoundException e) {
                logger.warn("", e);
            }
        }
    }

    /**
     * Method to handle the current directory/subdirectory being scanned.
     *
     * @param configData data to be returned
     * @param dir        Directory currently being handled
     * @param isSubdir   Is this a subdir?
     */
    public void handleDirectory(ConfigData configData, DirectoryHandle dir, boolean isSubdir) {
        if (!process(configData, dir)) {
            NukeItem ni;
            try {
                ni = new NukeItem(dir.lastModified() + _nuke_delay, dir, reasonFor(configData, dir), _nuke_mult, isSubdir, _debug, this,
                        (isSubdir ? dir.getParent() : dir).creationTime());
            } catch (FileNotFoundException e) {
                logger.warn("", e);
                return;
            }
            configData.setNukeItem(ni);
        }
    }

    /**
     * The reason of the nuke. Called after {@link #process} returned false, with the same arguments.
     *
     * @return x.nuke.reason; a type can name a reason of its own
     */
    protected String reasonFor(ConfigData configData, DirectoryHandle dir) {
        return _nuke_reason;
    }

    /** @return whether the section of the directory is one of x.section and not excluded */
    protected boolean coversSection(DirectoryHandle dir) {
        return _sections.contains(GlobalContext.getGlobalContext().getSectionManager().lookup(dir));
    }

    public abstract boolean process(ConfigData configData, DirectoryHandle dir);

}
