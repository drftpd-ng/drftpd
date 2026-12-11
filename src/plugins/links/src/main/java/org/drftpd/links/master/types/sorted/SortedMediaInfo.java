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
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.mediainfo.common.MediaInfo;
import org.drftpd.mediainfo.master.AudioLanguageRule;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the audio language(s) the mediainfo plugin stored on the files of a release.
 * Kept apart from {@link Sorted} so the links plugin only needs the mediainfo classes when a
 * {@code sortby=language} entry is configured.
 */
final class SortedMediaInfo {

    private SortedMediaInfo() {
    }

    /**
     * @return the "Language" of every audio stream of every file of the release (and of its
     * subdirectories matching {@code subdirs}, such as Sample) that has mediainfo data, null or
     * blank entries for streams without a language; null if no file has mediainfo data yet
     */
    static List<String> streamLanguages(DirectoryHandle release, Pattern subdirs) {
        List<String> languages = new ArrayList<>();
        boolean found = collect(release, languages);
        try {
            for (DirectoryHandle sub : release.getDirectoriesUnchecked()) {
                if (subdirs.matcher(sub.getName()).matches()) {
                    found |= collect(sub, languages);
                }
            }
        } catch (FileNotFoundException e) {
            // release no longer exists
        }
        return found ? languages : null;
    }

    private static boolean collect(DirectoryHandle dir, List<String> languages) {
        boolean found = false;
        try {
            for (FileHandle file : dir.getFilesUnchecked()) {
                MediaInfo info;
                try {
                    info = file.getPluginMetaData(MediaInfo.MEDIAINFO);
                } catch (KeyNotFoundException | FileNotFoundException e) {
                    continue;
                }
                found = true;
                for (HashMap<String, String> audio : info.getAudioInfos()) {
                    languages.add(audio.get("Language"));
                }
            }
        } catch (FileNotFoundException e) {
            // directory no longer exists
        }
        return found;
    }

    /**
     * Maps mediainfo languages ("German", "de", "ger", "English (US)") to English language names
     * ("German", "English") with the same table as the mediainfo audio-language nuke rule.
     * Values that map to no known language are kept as given. Blank entries are dropped.
     */
    static List<String> languageNames(List<String> languages) {
        Set<String> names = new LinkedHashSet<>();
        if (languages != null) {
            for (String language : languages) {
                if (language == null || language.trim().isEmpty()) {
                    continue;
                }
                String code = AudioLanguageRule.canonical(language);
                String name = code == null ? "" : Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH);
                names.add(name.isEmpty() ? language.trim() : name);
            }
        }
        return new ArrayList<>(names);
    }
}
