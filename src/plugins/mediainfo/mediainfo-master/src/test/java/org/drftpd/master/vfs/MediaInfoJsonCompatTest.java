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
package org.drftpd.master.vfs;

import org.drftpd.mediainfo.common.MediaInfo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.drftpd.master.vfs.PluginJsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * MediaInfo metadata in VFS files written by DrFTPD 4.x (json-compat fixtures).
 */
public class MediaInfoJsonCompatTest {

    @BeforeAll
    static void setUp() throws Exception {
        setUpVfs();
    }

    @AfterAll
    static void tearDown() throws Exception {
        tearDownVfs();
    }

    @Test
    public void mediaInfo() throws Exception {
        VirtualFileSystemFile file = (VirtualFileSystemFile) read("/generated/Compat.MediaInfo-GRP/compat.mkv");
        assertEquals("compatuser", file.getUsername());
        assertEquals(734003200L, file.getSize());
        MediaInfo mi = (MediaInfo) file.getPluginMap().get(MediaInfo.MEDIAINFO);
        assertEquals("compat.mkv", mi.getFileName());
        assertEquals(0x7E57L, mi.getChecksum());
        assertFalse(mi.getSampleOk());
        assertEquals(734003200L, mi.getActFileSize());
        assertEquals(734003300L, mi.getCalFileSize());
        assertEquals("Matroska", mi.getRealFormat());
        assertEquals("MKV", mi.getUploadedFormat());
        assertEquals(Map.of("Format", "Matroska", "Duration", "1 h 30 min", "File size", "700 MiB"), mi.getGeneralInfo());
        assertEquals(List.of(Map.of("Format", "AVC", "Width", "1 920 pixels", "Frame rate", "23.976 FPS")), mi.getVideoInfos());
        assertEquals(2, mi.getAudioInfos().size());
        assertEquals("Fran\u00e7ais", mi.getAudioInfos().get(1).get("Language"));
        assertEquals("DTS", mi.getAudioInfos().get(1).get("Format"));
        assertEquals(List.of(Map.of("Format", "UTF-8", "Language", "German")), mi.getSubInfos());
        roundTrip(file);
        roundTrip(read("/generated/Compat.MediaInfo-GRP"));
    }
}
