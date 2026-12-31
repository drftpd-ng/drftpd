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
package org.drftpd.mediainfo.common;

import org.drftpd.mediainfo.common.MediaInfoValues.Hdr;
import org.junit.jupiter.api.Test;

import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

import static org.drftpd.mediainfo.common.MediaInfoValues.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Values marked "recorded" are the output of MediaInfoLib 26.12 for two generated files. The others are written by hand
 * after the formats of other versions.
 */
class MediaInfoValuesTest {

    @Test
    void sizes() {
        assertEquals(OptionalInt.of(1920), pixels("1 920 pixels"), "recorded");
        assertEquals(OptionalInt.of(800), pixels("800 pixels"), "recorded");
        assertEquals(OptionalInt.of(1920), pixels("1\u00a0920 pixels"));
        assertEquals(OptionalInt.of(1920), pixels("1\u202f920 pixels"));
        assertEquals(OptionalInt.of(1920), pixels("1920 pixels"));
        assertEquals(OptionalInt.of(1920), pixels("1920pixels"));
        for (String text : new String[]{null, "", "1920", "19 20 pixels", "1 920 / 1 280 pixels", "1.5 pixels",
                "-5 pixels", "999 999 999 999 pixels", "1920 pixel wide"}) {
            assertEquals(OptionalInt.empty(), pixels(text), text);
        }
    }

    @Test
    void audioChannels() {
        assertEquals(OptionalInt.of(1), channels("1 channel"), "recorded");
        assertEquals(OptionalInt.of(6), channels("6 channels"));
        assertEquals(OptionalInt.empty(), channels("8 channels / 6 channels"));
        assertEquals(OptionalInt.empty(), channels("Object Based"));
    }

    @Test
    void frameRates() {
        assertEquals(OptionalDouble.of(23.976), frameRate("23.976 (24000/1001) FPS"), "recorded");
        assertEquals(OptionalDouble.of(24), frameRate("24.000 FPS"), "recorded");
        assertEquals(OptionalDouble.of(25), frameRate("25 fps"));
        assertEquals(OptionalDouble.empty(), frameRate("28.711 FPS (1536 SPF)"), "an audio stream");
        assertEquals(OptionalDouble.empty(), frameRate("Variable"));
        assertEquals(OptionalDouble.empty(), frameRate(null));
    }

    @Test
    void bitRates() {
        assertEquals(OptionalLong.of(1_874_000), bitRate("1 874 kb/s"), "recorded");
        assertEquals(OptionalLong.of(17_700_000), bitRate("17.7 Mb/s"), "recorded");
        assertEquals(OptionalLong.of(96_000), bitRate("96.0 kb/s"), "recorded");
        assertEquals(OptionalLong.of(1_500_000), bitRate("1500 Kbps"));
        assertEquals(OptionalLong.of(64), bitRate("64 b/s"));
        for (String text : new String[]{null, "Unknown", "1 509 kb/s / 640 kb/s", "5 000", "5 MB/s of it"}) {
            assertEquals(OptionalLong.empty(), bitRate(text), text);
        }
    }

    @Test
    void hdrFormats() {
        assertEquals(Set.of(Hdr.HDR10), hdr("SMPTE ST 2086, HDR10 compatible"), "recorded");
        assertEquals(Set.of(Hdr.DOLBY_VISION),
                hdr("Dolby Vision, Version 1.0, dvhe.05.06, BL+RPU"));
        assertEquals(Set.of(Hdr.DOLBY_VISION, Hdr.HDR10), hdr("Dolby Vision, Version 1.0, Profile 8.1, dvhe.08.06,"
                + " BL+RPU, HDR10 compatible / SMPTE ST 2086, HDR10 compatible"));
        assertEquals(Set.of(Hdr.HDR10_PLUS),
                hdr("SMPTE ST 2094 App 4, Version 1, HDR10+ Profile B compatible"));
        assertEquals(Set.of(Hdr.HLG), hdr("HLG"));
        assertEquals(Set.of(Hdr.OTHER), hdr("SMPTE ST 2086"));
        assertEquals(Set.of(), hdr(null));
        assertEquals(Set.of(), hdr(" "));
    }
}
