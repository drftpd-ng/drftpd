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
package org.drftpd.links.master.types.sorted;

import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.links.master.LinkConfigException;
import org.drftpd.links.master.LinkType;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.nuke.NukeUtils;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.SectionManagerInterface;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.LinkHandle;
import org.drftpd.master.vfs.ObjectNotValidException;
import org.drftpd.slave.exceptions.FileExistsException;
import org.drftpd.zipscript.common.flac.FlacInfo;
import org.drftpd.zipscript.common.flac.VorbisTag;
import org.drftpd.zipscript.common.mp3.ID3Tag;
import org.drftpd.zipscript.common.mp3.MP3Info;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Sorted views (issues #67 and #592): links to releases under {@code <dirname>/<value>/<linkname>},
 * where the value is the genre, year or artist of the release's ID3/FLAC tags (zipscript) or the
 * audio language reported by the mediainfo plugin.
 * <p>
 * Keys on top of the common ones: {@code x.sortby} (genre, year, artist or language, required),
 * {@code x.unknown} (bucket for a missing tag, default Unknown) and {@code x.subdirs} (regex of
 * subdirectory names, such as CD1 or Sample, that belong to their parent release).
 * {@code x.section} may list several sections separated by commas. The base directory must not
 * be inside one of the entry's sections, and only one SORTED entry may use a base directory.
 */
public class Sorted extends LinkType {

    static final String DEFAULT_SUBDIRS = "(?i)(sample|(cd|dvd|dis[ck])[0-9]+)";

    /** One lock for all SORTED entries (they share the event threads and the VFS). */
    private static final Object LOCK = new Object();

    /** Reads the metadata for this view of one directory: raw values, null when it has none. */
    interface MetadataReader {
        List<String> read(String dirPath);
    }

    private final SortBy _sortBy;
    private final String _base;
    private final String _unknown;
    private final Pattern _subdirs;
    /** lower-case section names of x.section, empty for all sections */
    private final Set<String> _sections;

    private SortedIndex _index;

    public Sorted(Properties p, int confnum, String type) {
        this(p, confnum, type, Sorted::lookupSectionBases);
    }

    /**
     * @param sectionBases maps the x.section names (empty list: all sections) to their base
     *                     directory paths, throwing LinkConfigException for an unknown name
     */
    Sorted(Properties p, int confnum, String type, Function<List<String>, Map<String, String>> sectionBases) {
        // x.section is a list here, the common code only knows one section
        super(withAllSections(p, confnum), confnum, type);
        String sortBy = p.getProperty(confnum + ".sortby", "").trim();
        _sortBy = SortBy.parse(sortBy);
        if (_sortBy == null) {
            throw new LinkConfigException(confnum + ".sortby='" + sortBy
                    + "' is not one of genre, year, artist, language - skipping links.conf entry " + confnum);
        }
        String dirname = p.getProperty(confnum + ".dirname", "");
        _base = SortedValues.baseDir(dirname);
        if (_base == null) {
            throw new LinkConfigException(confnum + ".dirname='" + dirname.trim()
                    + "' must be an absolute directory such as /MP3/SORTED/BY-GENRE - skipping links.conf entry " + confnum);
        }
        _unknown = SortedValues.cleanUnknown(p.getProperty(confnum + ".unknown", SortedValues.DEFAULT_UNKNOWN));
        String subdirs = p.getProperty(confnum + ".subdirs", DEFAULT_SUBDIRS).trim();
        try {
            _subdirs = Pattern.compile(subdirs.isEmpty() ? DEFAULT_SUBDIRS : subdirs);
        } catch (PatternSyntaxException e) {
            throw new LinkConfigException(confnum + ".subdirs is not a valid regex (" + e.getDescription()
                    + ") - skipping links.conf entry " + confnum);
        }
        List<String> sections = parseSections(p.getProperty(confnum + ".section", "*"));
        Map<String, String> bases;
        try {
            bases = sectionBases.apply(sections);
        } catch (LinkConfigException e) {
            throw new LinkConfigException(confnum + ".section: " + e.getMessage() + " - skipping links.conf entry " + confnum);
        }
        String inside = sectionContaining(_base, bases);
        if (inside != null) {
            throw new LinkConfigException(confnum + ".dirname=" + _base + " is inside section " + inside
                    + " of this entry, use a directory outside it such as /SORTED/BY-GENRE - skipping links.conf entry " + confnum);
        }
        Set<String> lower = new LinkedHashSet<>();
        for (String section : sections) {
            lower.add(section.toLowerCase(Locale.ROOT));
        }
        _sections = lower;
    }

    private static Properties withAllSections(Properties p, int confnum) {
        Properties copy = new Properties();
        copy.putAll(p);
        copy.setProperty(confnum + ".section", "*");
        return copy;
    }

    /** @return the section names of a comma separated x.section, empty for "*" or nothing */
    static List<String> parseSections(String value) {
        List<String> sections = new ArrayList<>();
        if (value != null) {
            for (String s : value.split(",")) {
                s = s.trim();
                if (s.equals("*")) {
                    return new ArrayList<>();
                }
                if (!s.isEmpty() && !sections.contains(s)) {
                    sections.add(s);
                }
            }
        }
        return sections;
    }

    /** @return the name of the section whose base directory contains {@code base}, null if none */
    static String sectionContaining(String base, Map<String, String> sectionBases) {
        String key = SortedValues.foldKey(base);
        for (Map.Entry<String, String> e : sectionBases.entrySet()) {
            String sectionBase = e.getValue();
            if (sectionBase == null || sectionBase.equals("/") || sectionBase.isEmpty()) {
                continue;
            }
            if (SortedValues.targets(key, SortedValues.foldKey(sectionBase))) {
                return e.getKey();
            }
        }
        return null;
    }

    private static Map<String, String> lookupSectionBases(List<String> names) {
        Map<String, String> bases = new LinkedHashMap<>();
        SectionManagerInterface sectionManager;
        try {
            sectionManager = GlobalContext.getGlobalContext().getSectionManager();
        } catch (NullPointerException e) {
            // no section manager (master not started, unit tests): nothing to check against
            return bases;
        }
        if (names.isEmpty()) {
            for (SectionInterface section : sectionManager.getSections()) {
                if (!section.getName().isEmpty()) {
                    bases.put(section.getName(), section.getBaseDirectory().getPath());
                }
            }
            return bases;
        }
        for (String name : names) {
            SectionInterface section = sectionManager.getSection(name);
            if (section == null || section.getName().isEmpty()) {
                throw new LinkConfigException("unknown section '" + name + "'");
            }
            bases.put(section.getName(), section.getBaseDirectory().getPath());
        }
        return bases;
    }

    /** Only one SORTED entry may own a view directory: entries sharing one would remove each other's links. */
    @Override
    public String getExclusiveDir() {
        return _base;
    }

    public SortBy getSortBy() {
        return _sortBy;
    }

    public String getBaseDir() {
        return _base;
    }

    public String getUnknown() {
        return _unknown;
    }

    /** The view's base directory; the value directory below it depends on the release. */
    @Override
    public String getDirName(DirectoryHandle dir) {
        return _base;
    }

    /**
     * @return the release a directory belongs to: its parent for a subdirectory such as CD1 or
     * Sample, else the directory itself
     */
    String releasePath(String dirPath) {
        int slash = dirPath.lastIndexOf('/');
        if (slash > 0 && _subdirs.matcher(dirPath.substring(slash + 1)).matches()) {
            return dirPath.substring(0, slash);
        }
        return dirPath;
    }

    /**
     * Creates (or moves to the right value directory) the links of the release {@code dir}
     * belongs to, if its metadata is known. Does nothing for a release without metadata.
     */
    @Override
    public void doCreateLink(DirectoryHandle dir) {
        String path = releasePath(dir.getPath());
        if (path.equals("/") || SortedValues.targets(path, _base)) {
            return;
        }
        DirectoryHandle release = new DirectoryHandle(path);
        if (!release.exists()) {
            return;
        }
        List<String> raws = readRawValues(release);
        if (raws == null) {
            return;
        }
        synchronized (LOCK) {
            // a wipe may have run while the metadata was read
            if (!release.exists()) {
                return;
            }
            link(release, SortedValues.values(raws, _unknown));
        }
    }

    /** Removes the links to {@code dir} and to anything inside it (wipe, rmd). */
    @Override
    public void doDeleteLink(DirectoryHandle dir) {
        synchronized (LOCK) {
            for (String linkPath : index().linksUnder(dir.getPath()).keySet()) {
                removeLink(linkPath);
            }
        }
    }

    /**
     * Follows a rename or move: links to the old path are removed and created again for the new
     * path from the release's metadata, which moves with it. A nuke (the name gains the nuke
     * prefix) removes the links when x.deleteon contains NUKE; an unnuke creates them again.
     */
    @Override
    protected void doRename(DirectoryHandle toDir, DirectoryHandle fromDir) {
        Set<String> newTargets = new LinkedHashSet<>();
        synchronized (LOCK) {
            boolean nukeDelete = getDeleteOnContains("nuke")
                    && SortedValues.isNuke(fromDir.getName(), toDir.getName(), NukeUtils._nukePrefix);
            for (Map.Entry<String, String> e : index().linksUnder(fromDir.getPath()).entrySet()) {
                removeLink(e.getKey());
                newTargets.add(SortedValues.retarget(e.getValue(), fromDir.getPath(), toDir.getPath()));
            }
            if (nukeDelete) {
                return;
            }
        }
        if (!(getDeleteOnContains("nuke") && toDir.getName().startsWith(NukeUtils._nukePrefix))) {
            newTargets.add(toDir.getPath());
        }
        for (String target : newTargets) {
            doCreateLink(new DirectoryHandle(target));
        }
    }

    /**
     * SITE FIXLINKS: creates the missing link of a release with metadata; in a value directory of
     * this view, removes links whose target is gone.
     */
    @Override
    public void doFixLink(DirectoryHandle dir) {
        String path = dir.getPath();
        if (SortedValues.targets(path, _base)) {
            if (!path.equals(_base) && dir.getParent().getPath().equals(_base)) {
                synchronized (LOCK) {
                    pruneDangling(dir);
                }
            }
            return;
        }
        if (path.equals(releasePath(path))) {
            doCreateLink(dir);
        }
    }

    /*
     * Metadata
     */

    /**
     * @return the raw values of the release for this view (an empty list or null entries mean
     * unknown), null when the metadata is not there (yet): no ID3/FLAC info on the directory or
     * on its x.subdirs directories (CD1...) for genre/year/artist, no mediainfo on any file for
     * language
     */
    private List<String> readRawValues(DirectoryHandle release) {
        if (_sortBy == SortBy.LANGUAGE) {
            try {
                List<String> streams = SortedMediaInfo.streamLanguages(release, _subdirs);
                return streams == null ? null : SortedMediaInfo.languageNames(streams);
            } catch (LinkageError e) {
                logger.warn("SORTED sortby=language needs the mediainfo plugin: {}", e.toString());
                return null;
            }
        }
        List<String> subdirNames = new ArrayList<>();
        try {
            for (DirectoryHandle sub : release.getDirectoriesUnchecked()) {
                subdirNames.add(sub.getName());
            }
        } catch (FileNotFoundException e) {
            return null;
        }
        return readWithSubdirs(release.getPath(), subdirNames, _subdirs, this::readTags);
    }

    /**
     * The zipscript stores the ID3/FLAC info on the directory holding the audio files, which is
     * CD1 (not the release) for a multi-disc release: reads the release first, then its
     * subdirectories matching {@code subdirs} in name order, and returns the first found.
     */
    static List<String> readWithSubdirs(String releasePath, Collection<String> subdirNames, Pattern subdirs,
                                        MetadataReader reader) {
        List<String> values = reader.read(releasePath);
        if (values != null) {
            return values;
        }
        List<String> names = new ArrayList<>(subdirNames);
        Collections.sort(names);
        for (String name : names) {
            if (subdirs.matcher(name).matches()) {
                values = reader.read(releasePath + "/" + name);
                if (values != null) {
                    return values;
                }
            }
        }
        return null;
    }

    private List<String> readTags(String dirPath) {
        DirectoryHandle dir = new DirectoryHandle(dirPath);
        try {
            MP3Info mp3 = dir.getPluginMetaData(MP3Info.MP3INFO);
            return Collections.singletonList(tagValue(_sortBy, mp3.getID3Tag()));
        } catch (KeyNotFoundException | FileNotFoundException e) {
            // no MP3 info, try FLAC
        }
        try {
            FlacInfo flac = dir.getPluginMetaData(FlacInfo.FLACINFO);
            return Collections.singletonList(tagValue(_sortBy, flac.getVorbisTag()));
        } catch (KeyNotFoundException | FileNotFoundException e) {
            return null;
        }
    }

    static String tagValue(SortBy sortBy, ID3Tag tag) {
        if (tag == null) {
            return null;
        }
        return switch (sortBy) {
            case GENRE -> tag.getGenre();
            case YEAR -> SortedValues.year(tag.getYear());
            case ARTIST -> tag.getArtist();
            default -> null;
        };
    }

    static String tagValue(SortBy sortBy, VorbisTag tag) {
        if (tag == null) {
            return null;
        }
        return switch (sortBy) {
            case GENRE -> tag.getGenre();
            case YEAR -> SortedValues.year(tag.getYear());
            case ARTIST -> tag.getArtist();
            default -> null;
        };
    }

    /*
     * VFS work, called with LOCK held
     */

    private SortedIndex index() {
        if (_index == null) {
            SortedIndex index = new SortedIndex();
            DirectoryHandle base = new DirectoryHandle(_base);
            try {
                for (DirectoryHandle valueDir : base.getDirectoriesUnchecked()) {
                    index.valueDir(valueDir.getName());
                    try {
                        for (LinkHandle link : valueDir.getLinksUnchecked()) {
                            try {
                                index.put(link.getPath(), link.getTargetString());
                            } catch (FileNotFoundException e) {
                                // link removed meanwhile
                            }
                        }
                    } catch (FileNotFoundException e) {
                        // value directory removed meanwhile
                    }
                }
            } catch (FileNotFoundException e) {
                // view not created yet
            }
            logger.debug("Indexed {} links under {}", index.size(), _base);
            _index = index;
        }
        return _index;
    }

    /**
     * @return the section name for ${section}, null when the release must not be linked (section
     * base or dated directory, not one of the x.section sections, x.sectionexclude, x.exclude, root)
     */
    private String sectionName(DirectoryHandle release) {
        if (release.getPath().matches(getExclude())) {
            return null;
        }
        if (release.isRoot() || release.getParent().isRoot()) {
            return null;
        }
        SectionInterface section = GlobalContext.getGlobalContext().getSectionManager().lookup(release);
        if (!section.getName().isEmpty()) {
            if (release.equals(section.getBaseDirectory())) {
                return null;
            }
            if (!section.getBaseDirectory().equals(section.getCurrentDirectory())
                    && release.getParent().equals(section.getBaseDirectory())) {
                // dated directory of a dated section
                return null;
            }
            if (section.getName().matches(getSectionExclude())) {
                return null;
            }
            if (!_sections.isEmpty() && !_sections.contains(section.getName().toLowerCase(Locale.ROOT))) {
                return null;
            }
            return section.getName();
        }
        if (!_sections.isEmpty()) {
            return null;
        }
        DirectoryHandle dir = release.getParent();
        while (!dir.getParent().isRoot()) {
            dir = dir.getParent();
        }
        return dir.getName();
    }

    private void link(DirectoryHandle release, List<String> values) {
        String target = release.getPath();
        String section = sectionName(release);
        Set<String> wanted = new LinkedHashSet<>();
        if (section != null) {
            for (String value : values) {
                // reuse a value directory differing only by case
                String dirName = index().valueDir(value);
                wanted.add(SortedValues.linkPath(_base, dirName, getLinkName(), release.getName(), section));
            }
        }
        for (String linkPath : index().linksTo(target)) {
            if (!wanted.contains(linkPath)) {
                removeLink(linkPath);
            }
        }
        for (String linkPath : wanted) {
            if (createOrUpdate(linkPath, target)) {
                index().put(linkPath, target);
            }
        }
    }

    private boolean createOrUpdate(String linkPath, String target) {
        int slash = linkPath.lastIndexOf('/');
        DirectoryHandle linkDir = new DirectoryHandle(linkPath.substring(0, slash));
        String name = linkPath.substring(slash + 1);
        if (!linkDir.exists() && !createDirectories(linkDir)) {
            logger.debug("Unable to create {}", linkDir);
            return false;
        }
        try {
            linkDir.getLinkUnchecked(name).setTarget(target);
            return true;
        } catch (FileNotFoundException e) {
            // no link yet
        } catch (ObjectNotValidException e) {
            logger.warn("{} exists and is not a link, not replacing it", linkPath);
            return false;
        }
        try {
            linkDir.createLinkUnchecked(name, target, "drftpd", "drftpd");
            return true;
        } catch (FileExistsException | FileNotFoundException e) {
            logger.debug("Unable to create link {}: {}", linkPath, e.getMessage());
            return false;
        }
    }

    private void removeLink(String linkPath) {
        index().remove(linkPath);
        LinkHandle link = new LinkHandle(linkPath);
        try {
            link.deleteUnchecked();
        } catch (FileNotFoundException e) {
            // already gone
        }
        removeIfEmpty(link.getParent());
    }

    private void pruneDangling(DirectoryHandle valueDir) {
        try {
            for (LinkHandle link : new ArrayList<>(valueDir.getLinksUnchecked())) {
                try {
                    link.getTargetDirectoryUnchecked();
                } catch (FileNotFoundException | ObjectNotValidException e) {
                    index().remove(link.getPath());
                    try {
                        link.deleteUnchecked();
                    } catch (FileNotFoundException ignore) {
                        // already gone
                    }
                }
            }
        } catch (FileNotFoundException e) {
            return;
        }
        removeIfEmpty(valueDir);
    }

    /** Removes a value directory once its last link is gone (never the base directory itself). */
    private void removeIfEmpty(DirectoryHandle valueDir) {
        if (!valueDir.getParent().getPath().equals(_base)) {
            return;
        }
        try {
            if (valueDir.isEmptyUnchecked()) {
                valueDir.deleteUnchecked();
                index().removeValueDir(valueDir.getName());
            }
        } catch (FileNotFoundException e) {
            // already gone
        }
    }

    @Override
    public String toString() {
        return super.toString() + "#sortby=" + _sortBy.name().toLowerCase() + "#base=" + _base;
    }
}
