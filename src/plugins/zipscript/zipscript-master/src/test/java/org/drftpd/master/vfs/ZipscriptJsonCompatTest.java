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

import org.drftpd.zipscript.common.flac.FlacInfo;
import org.drftpd.zipscript.common.mp3.MP3Info;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.drftpd.zipscript.common.zip.DizInfo;
import org.drftpd.zipscript.master.sfv.SFVAnnouncer;
import org.drftpd.zipscript.master.zip.ZipAnnouncer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.drftpd.master.vfs.PluginJsonCompat.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Zipscript metadata (SFV, MP3, FLAC, zip/diz) in VFS files written by DrFTPD 4.x (json-compat fixtures).
 */
public class ZipscriptJsonCompatTest {

    @BeforeAll
    static void setUp() throws Exception {
        setUpVfs();
    }

    @AfterAll
    static void tearDown() throws Exception {
        tearDownVfs();
    }

    @Test
    public void sfv() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/Compat.SFV-GRP");
        assertEquals("compatuser", dir.getUsername());
        SFVInfo sfv = (SFVInfo) dir.getPluginMap().get(SFVInfo.SFVINFO);
        assertEquals("compat.sfv", sfv.getSFVFileName());
        assertEquals(0x0BADBEEFL, sfv.getChecksum());
        assertEquals(2, sfv.getSize());
        // case insensitive lookups are what the zipscript relies on
        assertTyped(123L, sfv.getEntries().get("COMPAT.R00"));
        assertTyped(3238282693L, sfv.getEntries().get("compat.r01"));
        assertTyped(true, dir.getPluginMap().get(SFVAnnouncer.SFV_FIRST));
        assertTyped(false, dir.getPluginMap().get(SFVAnnouncer.SFV_HALFWAY));
        assertTyped(true, dir.getPluginMap().get(SFVAnnouncer.SFV_COMPLETE));
        assertEquals(Set.of("compat.r00", "compat.r01", "compat.sfv"), dir.getInodeNames());
        roundTrip(dir);
        VirtualFileSystemFile r01 = (VirtualFileSystemFile) read("/generated/Compat.SFV-GRP/compat.r01");
        assertEquals(3238282693L, r01.getChecksum());
        assertEquals(10L, r01.getXfertime());
        roundTrip(r01);
    }

    /** A release of the test bed with its SFV information */
    @Test
    public void bedSfv() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/bed/SFV-Release");
        assertEquals("rfq20437", dir.getUsername());
        assertEquals("request", dir.getGroup());
        assertEquals(122934L, dir.getSize());
        SFVInfo sfv = (SFVInfo) dir.getPluginMap().get(SFVInfo.SFVINFO);
        assertEquals("rel.sfv", sfv.getSFVFileName());
        assertEquals(2427135227L, sfv.getChecksum());
        assertEquals(3, sfv.getSize());
        assertTyped(3238282693L, sfv.getEntries().get("R01.RAR"));
        assertTyped(156946386L, sfv.getEntries().get("r02.rar"));
        assertTyped(3003772148L, sfv.getEntries().get("r03.rar"));
        assertTyped(true, dir.getPluginMap().get(SFVAnnouncer.SFV_COMPLETE));
        assertTyped(true, dir.getPluginMap().get(SFVAnnouncer.SFV_FIRST));
        roundTrip(dir);
        VirtualFileSystemFile r01 = (VirtualFileSystemFile) read("/bed/SFV-Release/r01.rar");
        assertEquals(3238282693L, r01.getChecksum());
        roundTrip(r01);
    }

    @Test
    public void mp3() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/Compat.MP3-GRP");
        VirtualFileSystemFile file = (VirtualFileSystemFile) read("/generated/Compat.MP3-GRP/01-compat-track.mp3");
        for (VirtualFileSystemInode inode : new VirtualFileSystemInode[]{dir, file}) {
            MP3Info info = (MP3Info) inode.getPluginMap().get(MP3Info.MP3INFO);
            assertEquals(320000, info.getBitrate());
            assertEquals("44100", info.getSamplerate());
            assertEquals("CBR", info.getEncodingtype());
            assertEquals("Joint Stereo", info.getStereoMode());
            assertEquals(183.5F, info.getRuntime());
            assertEquals("Comp\u00e4t Artist", info.getID3Tag().getArtist());
            assertEquals("Album \"X\"", info.getID3Tag().getAlbum());
            assertEquals("Track", info.getID3Tag().getTitle());
            assertEquals("1995", info.getID3Tag().getYear());
            roundTrip(inode);
        }
    }

    @Test
    public void flac() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/Compat.FLAC-GRP");
        VirtualFileSystemFile file = (VirtualFileSystemFile) read("/generated/Compat.FLAC-GRP/01-compat-track.flac");
        for (VirtualFileSystemInode inode : new VirtualFileSystemInode[]{dir, file}) {
            FlacInfo info = (FlacInfo) inode.getPluginMap().get(FlacInfo.FLACINFO);
            assertEquals(96000, info.getSamplerate());
            assertEquals(2, info.getChannels());
            assertEquals(241.25F, info.getRuntime());
            assertEquals("Flac Artist", info.getVorbisTag().getArtist());
            assertEquals("Flac Album", info.getVorbisTag().getAlbum());
            assertEquals("Flac Title", info.getVorbisTag().getTitle());
            assertEquals("2001", info.getVorbisTag().getYear());
            assertEquals("Electronic", info.getVorbisTag().getGenre());
            assertEquals(1, info.getVorbisTag().getTrack());
            roundTrip(inode);
        }
    }

    @Test
    public void zip() throws Exception {
        VirtualFileSystemDirectory dir = (VirtualFileSystemDirectory) read("/generated/Compat.Zip-GRP");
        DizInfo diz = (DizInfo) dir.getPluginMap().get(DizInfo.DIZINFO);
        assertTrue(diz.isValid());
        assertEquals(3, diz.getTotal());
        assertEquals("Compat [01/03]\nline 2", diz.getString());
        assertTyped(true, dir.getPluginMap().get(ZipAnnouncer.ZIP_HALFWAY));
        roundTrip(dir);
        roundTrip(read("/generated/Compat.Zip-GRP/compat1.zip"));
    }
}
