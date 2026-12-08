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
package org.drftpd.master.sitebot;

import org.drftpd.master.sitebot.config.PathMatcher;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AnnounceWriter.getPath with a path matcher, as used for the WIPE of a dated directory.
 */
public class AnnounceWriterGetPathTest {

    private static AnnounceWriter writer(String pattern, boolean regex) {
        return new AnnounceWriter(new PathMatcher(pattern, regex), new ArrayList<>(), "MP3");
    }

    // Characterization: results that worked before must not change.

    @Test
    public void releaseUnderDatedDirIsRelative() {
        assertEquals("Release-GRP",
                writer("/MP3/****-****/*", false).getPath(new DirectoryHandle("/MP3/2023-1027/Release-GRP")));
    }

    @Test
    public void releaseUnderPlainSectionIsRelative() {
        assertEquals("Release-GRP", writer("/MP3/*", false).getPath(new DirectoryHandle("/MP3/Release-GRP")));
    }

    @Test
    public void regexAnnounceGroupIsKept() {
        assertEquals("Release-GRP", writer("/MP3/[^/]+/(?<announce>[^/]+)/", true)
                .getPath(new DirectoryHandle("/MP3/2023-1027/Release-GRP")));
    }

    @Test
    public void regexTruncateGroupIsKept() {
        assertEquals("/2023-1027/Release-GRP", writer("(?<truncate>/MP3)/.*", true)
                .getPath(new DirectoryHandle("/MP3/2023-1027/Release-GRP")));
    }

    // The fixed cases: a wiped dated directory itself.

    @Test
    public void datedDirItselfDoesNotThrow() {
        // The pattern prefix is as long as the path: substring(15) on a 14 character path
        assertEquals("2023-1027", writer("/MP3/****-****/*", false).getPath(new DirectoryHandle("/MP3/2023-1027")));
    }

    @Test
    public void datedDirItselfIsNotAnnouncedEmpty() {
        // The prefix is exactly one character shorter than the path: substring gave ""
        assertEquals("2023-1", writer("/MP3/****-/*", false).getPath(new DirectoryHandle("/MP3/2023-1")));
    }

    @Test
    public void regexTruncateLongerThanPathDoesNotThrow() {
        assertEquals("2023-1027", writer("(?<truncate>/MP3/2023-1027)/?", true)
                .getPath(new DirectoryHandle("/MP3/2023-1027")));
    }

    @Test
    public void regexEmptyAnnounceFallsBackToName() {
        assertEquals("2023-1027", writer("/MP3/(?<announce>[^/]*)/?.*", true)
                .getPath(new DirectoryHandle("/MP3/2023-1027")));
    }
}
