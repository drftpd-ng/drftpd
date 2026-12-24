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
package org.drftpd.rulescheck.master.rules;

import org.drftpd.rulescheck.master.rules.MediaFiles.MediaFile;
import org.drftpd.rulescheck.master.rules.RuleSet.Finding;
import org.drftpd.rulescheck.master.rules.RuleSet.Findings;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class MediaCheckTest {

    /** {@code V Format=AVC, Width=1 920 pixels; A Language=English; G Format=Matroska} */
    static MediaFile media(String streams) {
        List<HashMap<String, String>> videos = new ArrayList<>();
        List<HashMap<String, String>> audios = new ArrayList<>();
        HashMap<String, String> general = null;
        for (String stream : streams.split(";")) {
            HashMap<String, String> values = new HashMap<>();
            String text = stream.trim();
            for (String value : text.substring(Math.min(text.length(), 1)).split(",")) {
                if (!value.isBlank()) {
                    values.put(value.substring(0, value.indexOf('=')).trim(),
                            value.substring(value.indexOf('=') + 1).trim());
                }
            }
            switch (text.isEmpty() ? ' ' : text.charAt(0)) {
                case 'V' -> videos.add(values);
                case 'A' -> audios.add(values);
                case 'G' -> general = values;
                default -> assertEquals("", text);
            }
        }
        return new MediaFile(general, videos, audios);
    }

    private static Findings check(String rule, String name, String... files) throws RuleFileException {
        return checkUncertain(null, rule, name, files);
    }

    private static Findings checkUncertain(String uncertain, String rule, String name, String... files)
            throws RuleFileException {
        RuleSet set = RuleSetLoaderTest.parse("name=t\nversion=1\nbind.1=/T/*\nanchor=episode\nvocab.codec=H.264\n"
                + "rule.1.id=M\nrule.1.check=" + rule.replace(";", "\nrule.1."));
        List<MediaFile> media = new ArrayList<>();
        for (String file : files) {
            media.add(media(file));
        }
        return set.checkMedia(name, new MediaFiles(media, uncertain), new RegexBudget(1000));
    }

    /** Cells: tags of the name, streams of the file, expected: pass, unknown or the detail of the failure */
    private static Stream<DynamicTest> table(String rule, String... rows) {
        return TestTable.of(c -> {
            Findings result = check(rule, "Show.S01E01." + c[0] + "-GRP", c[1]);
            String actual = !result.failed().isEmpty() ? result.failed().getFirst().detail()
                    : result.unknown().isEmpty() ? "pass" : "unknown";
            assertEquals(c[2], actual, () -> result.unknown().stream().map(Finding::detail).toList().toString());
        }, rows);
    }

    @TestFactory
    Stream<DynamicTest> resolution() {
        return table("media.resolution;map=720p:1280x720, 1080p:1920x1080",
            "1080p     | V Width=1 920 pixels, Height=800 pixels   | pass",
            "1080p     | V Width=1 440 pixels, Height=1 080 pixels | pass",
            "1080P     | V Width=1 920 pixels                      | pass",
            "1080p     | V Width=1 280 pixels, Height=720 pixels   | 1080p, but the video is 1280x720",
            "1080p     | V Width=1 280 pixels                      | unknown",
            "1080p     | V Width=wide, Height=720 pixels           | unknown",
            "1080p     | V                                         | unknown",
            "1080p     | A Language=English                        | unknown",
            "1080p     | V Width=1 280 pixels, Height=720 pixels; V Width=1 280 pixels, Height=720 pixels | unknown",
            "1080p.720p | V Width=640 pixels, Height=480 pixels    | unknown",
            "HDTV      | V Width=640 pixels, Height=480 pixels     | pass");
    }

    @TestFactory
    Stream<DynamicTest> codec() {
        return table("media.codec;map=x264:AVC+x264, H264:AVC, H.264:AVC, x265:HEVC+x265",
            "x264      | V Format=AVC, Writing library=x264 core 165 r3223 0480cb0 | pass",
            "x264      | V Format=AVC, Writing library=Other encoder | x264, but the video was written by Other encoder",
            "x264      | V Format=AVC                              | unknown",
            "x264      | V Format=HEVC                             | x264, but the video is HEVC",
            "H.264     | V Format=avc                              | pass",
            "h264      | V Format=HEVC                             | h264, but the video is HEVC",
            "x264      | V Width=5 pixels                          | unknown",
            "x264.x265 | V Format=VP9                              | unknown",
            "XviD      | V Format=HEVC                             | pass");
    }

    @TestFactory
    Stream<DynamicTest> hdr() {
        return table("media.hdr;map=HDR:hdr, HDR10:hdr10, HDR10Plus:hdr10plus, DV:dolbyvision, HLG:hlg",
            "HDR       | V HDR format=SMPTE ST 2086                | pass",
            "HDR       | V Transfer characteristics=PQ             | pass",
            "HDR       | V Transfer characteristics=BT.709         | HDR, but the video has no HDR (BT.709)",
            "HDR       | V Transfer characteristics=BT.2020 (10-bit) | unknown",
            "HDR       | V Format=HEVC                             | unknown",
            "HLG       | V Transfer characteristics=HLG            | pass",
            "HDR10     | V HDR format=HDR10 compatible             | pass",
            "HDR10     | V HDR format=HDR10+ Profile B compatible  | pass",
            "HDR10     | V HDR format=SMPTE ST 2094 App 4          | pass",
            "HDR10     | V HDR format=Dolby Vision                 | HDR10, but the HDR format is Dolby Vision",
            "HDR10Plus | V HDR format=HDR10 compatible             | HDR10Plus, but the HDR format is HDR10 compatible",
            "HDR10     | V Transfer characteristics=PQ             | unknown",
            "HDR10     | V HDR format=SMPTE ST 2086                | unknown",
            "DV        | V HDR format=HDR10 compatible             | DV, but the HDR format is HDR10 compatible",
            "DV        | V Transfer characteristics=BT.709         | unknown",
            "DV.HDR10  | V HDR format=Dolby Vision / HDR10 compatible | pass",
            "WEB       | V HDR format=HDR10 compatible             | pass");
    }

    @TestFactory
    Stream<DynamicTest> audio() {
        return table("media.audio;multi=MULTi, DUAL;map=FRENCH:French, GERMAN:de",
            "MULTi     | A Language=French; A Language=English     | pass",
            "MULTi     | A Language=English                        | MULTi, but there is one audio stream",
            "MULTi     | A Language=English; A Language=en-US      | MULTi, but every audio stream is en",
            "MULTi     | A Language=English; A Format=DTS          | unknown",
            "DUAL      | V Format=AVC                              | unknown",
            "FRENCH    | A Language=fr                             | pass",
            "FRENCH    | A Language=English; A Language=German     | FRENCH, but the audio is de, en",
            "FRENCH    | A Language=English; A Language=Klingonese | unknown",
            "German    | A Language=German                         | pass",
            "WEB       | A Language=English                        | pass");
    }

    @TestFactory
    Stream<DynamicTest> frameRate() {
        return table("media.framerate;allowed=23.976, 25",
            "x | V Frame rate=23.976 (24000/1001) FPS                       | pass",
            "x | V Frame rate=25.000 FPS, Frame rate mode=Constant          | pass",
            "x | V Frame rate=24.000 FPS                                    | 24.0 fps, allowed: 23.976, 25",
            "x | V Frame rate=24.000 FPS, Frame rate mode=Variable          | unknown",
            "x | V Format=AVC                                               | unknown");
    }

    @TestFactory
    Stream<DynamicTest> bitRate() {
        return table("media.bitrate;min=2000",
            "x | V Bit rate=2 000 kb/s                     | pass",
            "x | V Bit rate=17.7 Mb/s                      | pass",
            "x | V Bit rate=1 874 kb/s                     | video of 1874 kb/s, at least 2000 expected",
            "x | V Nominal bit rate=1 500 kb/s             | unknown");
    }

    @TestFactory
    Stream<DynamicTest> container() {
        return table("media.container;allowed=Matroska, MPEG-4",
            "x | G Format=matroska   | pass",
            "x | G Format=AVI        | AVI, allowed: Matroska, MPEG-4",
            "x | G Format version=4  | unknown",
            "x | V Format=AVC        | unknown");
    }

    @Test
    void severalFiles() throws Exception {
        String rule = "media.codec;map=H264:AVC";
        String name = "Show.S01E01.H264-GRP";
        String good = "V Format=AVC";
        String bad = "V Format=HEVC";
        String none = "V Width=1 pixels";
        assertEquals("no media data", check(rule, name).unknown().getFirst().detail());
        assertEquals(1, check(rule, name, bad, bad).failed().size());
        for (Findings doubt : List.of(check(rule, name, bad, none, bad), check(rule, name, none, bad),
                checkUncertain("a media file has no data", rule, name, bad))) {
            assertEquals(List.of(), doubt.failed());
            assertEquals(1, doubt.unknown().size());
        }
        Findings passed = checkUncertain("a media file has no data", rule, name, good);
        assertTrue(passed.failed().isEmpty() && passed.unknown().isEmpty());
        assertTrue(check(rule, name, bad, good).failed().isEmpty());
        assertEquals("not the same in every media file (H264, but the video is HEVC)",
                check(rule, name, bad, good).unknown().getFirst().detail());
        Findings pass = check(rule, name, none, good);
        assertTrue(pass.failed().isEmpty() && pass.unknown().isEmpty());
        assertEquals(1, check(rule, name, none).unknown().size());
    }

    @Test
    void noAnchorIsUnknown() throws Exception {
        for (String rule : List.of("media.resolution;map=1080p:1920x1080", "media.codec;map=H264:AVC",
                "media.hdr;map=HDR:hdr", "media.audio;multi=MULTi")) {
            Findings result = check(rule, "Show.1080p.H264.HDR.MULTi-GRP",
                    "V Format=X, Width=1 pixels, Height=1 pixels, HDR format=HLG; A Language=English");
            assertEquals(1, result.unknown().size(), rule);
            assertEquals(List.of(), result.failed(), rule);
        }
    }

    @Test
    void theLanguageOfARuleMustBeKnown() {
        RuleFileException e = assertThrows(RuleFileException.class,
                () -> check("media.audio;map=KLINGON:Klingonese", "x"));
        assertTrue(e.getMessage().contains("'KLINGON:Klingonese' is not valid for media.audio"), e.getMessage());
        assertTrue(assertThrows(RuleFileException.class, () -> check("media.audio", "x")).getMessage()
                .contains("media.audio needs multi or map"));
    }
}
