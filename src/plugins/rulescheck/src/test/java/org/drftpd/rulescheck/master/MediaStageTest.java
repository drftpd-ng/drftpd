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
package org.drftpd.rulescheck.master;

import org.drftpd.common.vfs.CaseInsensitiveTreeMap;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.mediainfo.common.MediaInfo;
import org.drftpd.rulescheck.master.metadata.RulesCheckResult;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.drftpd.zipscript.common.sfv.SFVInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The media stage on a real virtual file system, with the data the mediainfo plugin stores on the files.
 */
class MediaStageTest {

    private static final String RULES = """
            name=tv
            version=1
            bind.1=/TV/*
            anchor=none
            rule.1.id=M
            rule.1.check=media.codec
            rule.1.map=H264:AVC
            """;

    private static final String REL = "/TV/Show.H264-GRP";

    @TempDir
    Path dir;

    private TestSite _site;
    private RulesCheckManager _manager;
    private DirectoryHandle _release;
    private FileHandle _sample;

    @BeforeEach
    void setUp() throws Exception {
        _site = new TestSite(dir);
        _manager = new RulesCheckManager(_site.stateFile(), new AutoNuker());
        _site.configure(_manager, RULES);
        _release = TestSite.mkdir(REL);
        TestSite.mkdir(REL + "/Sample");
        _sample = _site.file(REL + "/Sample/sample.mkv", 10);
    }

    @AfterEach
    void tearDown() {
        _site.close();
    }

    private static MediaInfo video(String format) {
        MediaInfo media = new MediaInfo();
        media.addVideoInfo(new HashMap<>(Map.of("Format", format)));
        return media;
    }

    private StageResult read(MediaInfo media) throws Exception {
        _sample.addPluginMetaData(MediaInfo.MEDIAINFO, media);
        _manager.mediaRead(_sample.getParent());
        assertNull(RulesCheckManager.stored(_sample.getParent()));
        return RulesCheckManager.stored(_release).getStage(RulesCheckResult.STAGE_MEDIA);
    }

    @Test
    void theSampleIsCheckedForItsRelease() throws Exception {
        assertEquals(StageResult.PASS, read(video("AVC")).getStatus());
        StageResult failed = read(video("HEVC"));
        assertEquals("H264, but the video is HEVC", failed.getViolations().getFirst().getDetail());
        assertTrue(read(video("HEVC")).sameAs(failed));
        assertFalse(read(video("AVC")).sameAs(failed));
    }

    @Test
    void damagedOrReplacedFilesSayNothing() throws Exception {
        MediaInfo damaged = video("HEVC");
        damaged.setSampleOk(false);
        assertEquals(StageResult.UNKNOWN, read(damaged).getStatus());
        MediaInfo old = video("HEVC");
        old.setChecksum(5);
        assertEquals(StageResult.UNKNOWN, read(old).getStatus());
    }

    /** One file fails: is it certain that no other one is right? */
    @Test
    void nothingFailsWhileAMediaFileIsNotKnown() throws Exception {
        assertEquals(StageResult.FAIL, read(video("HEVC")).getStatus());
        FileHandle main = _site.file(REL + "/show.MKV", 10);
        assertEquals(StageResult.UNKNOWN, read(video("HEVC")).getStatus(), "no data");
        MediaInfo old = video("HEVC");
        old.setChecksum(5);
        main.addPluginMetaData(MediaInfo.MEDIAINFO, old);
        assertEquals(StageResult.UNKNOWN, read(video("HEVC")).getStatus(), "replaced");
        MediaInfo damaged = video("HEVC");
        damaged.setSampleOk(false);
        main.addPluginMetaData(MediaInfo.MEDIAINFO, damaged);
        assertEquals(StageResult.UNKNOWN, read(video("HEVC")).getStatus(), "damaged");
        main.addPluginMetaData(MediaInfo.MEDIAINFO, video("HEVC"));
        assertEquals(StageResult.FAIL, read(video("HEVC")).getStatus());
    }

    @Test
    void whatIsAMediaFile() throws Exception {
        _site.file(REL + "/show.rar", 10);
        _site.file(REL + "/show.nfo", 10);
        assertEquals(StageResult.FAIL, read(video("HEVC")).getStatus());
        // Not a video by its name, but mediainfo reads files of this kind here
        FileHandle odd = _site.file(REL + "/one.xyz", 10);
        odd.addPluginMetaData(MediaInfo.MEDIAINFO, video("HEVC"));
        assertEquals(StageResult.FAIL, read(video("HEVC")).getStatus());
        _site.file(REL + "/two.xyz", 10);
        assertEquals(StageResult.UNKNOWN, read(video("HEVC")).getStatus());
    }

    @Test
    void aMediaFileOfTheSfvThatIsStillToCome() throws Exception {
        CaseInsensitiveTreeMap<String, Long> entries = new CaseInsensitiveTreeMap<>();
        entries.put("show.rar", 1L);
        SFVInfo sfv = new SFVInfo();
        sfv.setSFVFileName("a.sfv");
        sfv.setEntries(entries);
        _site.file(REL + "/a.sfv", 1);
        _release.addPluginMetaData(SFVInfo.SFVINFO, sfv);
        assertEquals(StageResult.FAIL, read(video("HEVC")).getStatus(), "archives are never read");
        entries.put("show.mkv", 1L);
        _release.addPluginMetaData(SFVInfo.SFVINFO, sfv);
        assertEquals(StageResult.UNKNOWN, read(video("HEVC")).getStatus());
    }

    @Test
    void siteRulescheckHasTheStageAndUnknownWithoutData() throws Exception {
        assertEquals(List.of("name", "media"), List.copyOf(_manager.checkAll(_release).keySet()));
        assertEquals(StageResult.UNKNOWN, _manager.checkAllAndStore(_release, "op").get("media").getStatus());
        assertEquals(List.of("M"), RulesCheckManager.stored(_release).getStage(RulesCheckResult.STAGE_MEDIA)
                .getUnknownRules());
    }

    @Test
    void nothingIsStoredWithoutMediaRules() throws Exception {
        _site.configure(_manager, "name=t\nversion=1\nbind.1=/TV/*\nrule.1.id=N\nrule.1.check=name.group\n");
        _sample.addPluginMetaData(MediaInfo.MEDIAINFO, video("HEVC"));
        _manager.mediaRead(_release);
        assertNull(RulesCheckManager.stored(_release));
    }
}
