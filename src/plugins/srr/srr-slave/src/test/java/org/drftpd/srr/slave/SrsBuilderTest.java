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
package org.drftpd.srr.slave;

import org.drftpd.srr.common.SrrProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.CRC32;

import static org.drftpd.srr.slave.SampleBytes.*;
import static org.junit.jupiter.api.Assertions.*;

public class SrsBuilderTest {

    @TempDir
    Path tmp;

    private byte[] build(byte[] sample) throws IOException {
        return build(sample, Long.MAX_VALUE);
    }

    private byte[] build(byte[] sample, long maxBytes) throws IOException {
        Path file = tmp.resolve("sample.bin");
        Files.write(file, sample);
        return SrsBuilder.build(new SampleFile(file), "rel-sample.mkv", maxBytes);
    }

    private String refused(byte[] sample) {
        return assertThrows(SampleException.class, () -> build(sample)).getMessage();
    }

    private static void checkFile(SrsReplay r, byte[] sample) {
        assertArrayEquals(sample, r.rebuilt);
        CRC32 crc = new CRC32();
        crc.update(sample);
        assertEquals(crc.getValue(), r.crc);
        assertEquals(sample.length, r.size);
        assertEquals("rel-sample.mkv", r.fileName);
        assertEquals("DrFTPD", r.appName);
        assertEquals(3, r.fileFlags);
    }

    private static void checkTrack(SrsReplay r, long number, int flags, byte[] data) {
        SrsReplay.Track t = r.tracks.get(number);
        assertEquals(flags, t.flags());
        assertEquals(data.length, t.length());
        assertEquals(0, t.matchOffset());
        assertArrayEquals(Arrays.copyOf(data, Math.min(256, data.length)), t.signature());
    }

    @Test
    public void mkv() throws IOException {
        byte[] sample = SampleBytes.mkv();
        byte[] srs = build(sample);
        SrsReplay r = SrsReplay.mkv(srs, sample);
        checkFile(r, sample);
        assertEquals(List.of(1L, 2L), List.copyOf(r.tracks.keySet()));
        checkTrack(r, 1, 0, cat(data(1, 100), data(3, 200)));
        checkTrack(r, 2, 0, cat(data(2, 300), data(4, 400), data(5, 64), data(6, 240)));
        // track data (1304) and the attachment (500) are gone
        assertTrue(srs.length < sample.length - 1804 + 700, "SRS has " + srs.length + " bytes");
    }

    /** Text with one byte that is not ASCII at each of the given positions. */
    private static byte[] text(int length, int... binary) {
        byte[] b = new byte[length];
        Arrays.fill(b, (byte) 'a');
        for (int i : binary) {
            b[i] = (byte) 200;
        }
        return b;
    }

    /** Lengths computed with the rule of pyReSample. */
    @Test
    public void mkvSignatureGoesOnWhileItEndsInText() throws IOException {
        assertEquals(256, SampleTrack.blockSignatureLength(text(600, 255), 600, 0));
        assertEquals(256, SampleTrack.blockSignatureLength(text(600, 192), 600, 0));
        assertEquals(512, SampleTrack.blockSignatureLength(text(600, 191, 511), 600, 0));
        assertEquals(768, SampleTrack.blockSignatureLength(text(1000, 710), 1000, 0));
        assertEquals(412, SampleTrack.blockSignatureLength(text(1000, 400), 1000, 100));
        // the last step that counts, then the first that does not
        assertEquals(9984, SampleTrack.blockSignatureLength(text(9984, 9983), 9984, 0));
        assertEquals(256, SampleTrack.blockSignatureLength(text(9984), 20000, 0));
        assertEquals(246, SampleTrack.blockSignatureLength(text(5), 5, 10));
        assertEquals(56, SampleTrack.blockSignatureLength(text(60, 58), 60, 200));

        // track 1 starts with encoder options, track 2 has text lines
        byte[] options = text(3000, 710);
        byte[] sample = cat(element("1a45dfa3", element("4282", "matroska".getBytes())),
                element("18538067", element("1f43b675", block("a3", 1, 0, options), block("a3", 2, 0, text(100)),
                        block("a3", 1, 0, data(1, 500)), block("a3", 2, 0, text(100)), block("a3", 2, 0, text(100)))));
        SrsReplay r = SrsReplay.mkv(build(sample), sample);
        checkFile(r, sample);
        assertArrayEquals(Arrays.copyOf(options, 768), r.tracks.get(1L).signature());
        assertArrayEquals(text(256), r.tracks.get(2L).signature());
        assertEquals(3500, r.tracks.get(1L).length());
    }

    @Test
    public void mkvSegmentOfUnknownSize() throws IOException {
        byte[] sample = mkvWithSegmentSize(hex("01ffffffffffffff"));
        checkFile(SrsReplay.mkv(build(sample), sample), sample);
    }

    @Test
    public void avi() throws IOException {
        byte[] sample = SampleBytes.avi();
        SrsReplay r = SrsReplay.avi(build(sample), sample);
        checkFile(r, sample);
        checkTrack(r, 0, 0, cat(data(11, 400), data(13, 50)));
        checkTrack(r, 1, 0, cat(data(12, 33), data(14, 600)));
    }

    @Test
    public void mp4WithMoovBeforeOrAfterTheData() throws IOException {
        for (boolean moovFirst : new boolean[]{true, false}) {
            byte[] sample = SampleBytes.mp4(moovFirst, null);
            SrsReplay r = SrsReplay.mp4(build(sample), sample);
            checkFile(r, sample);
            checkTrack(r, 1, 0, MP4_VIDEO);
            checkTrack(r, 70000, 8, MP4_AUDIO);
        }
    }

    @Test
    public void mp4WithOtherMdatHeaders() throws IOException {
        byte[] wide = cat(be(1), "mdat".getBytes(), be(0, 16 + 700));
        byte[] toTheEnd = cat(be(0), "mdat".getBytes());
        byte[] zeros = cat(new byte[8], be(8 + 700), "mdat".getBytes());
        for (byte[] header : new byte[][]{wide, toTheEnd, zeros}) {
            byte[] sample = SampleBytes.mp4(true, header);
            SrsReplay r = SrsReplay.mp4(build(sample), sample);
            checkFile(r, sample);
            checkTrack(r, 1, 0, MP4_VIDEO);
        }
    }

    @Test
    public void otherFormatsAreUnsupported() {
        assertTrue(refused(data(1, 1000)).startsWith("unsupported"));
        assertTrue(refused(cat("fLaC".getBytes(), new byte[100])).startsWith("unsupported"));
        assertTrue(refused(list("RIFF", "WAVE", chunk("data", new byte[100]))).startsWith("unsupported"));
        assertTrue(refused(new byte[0]).startsWith("too small"));
    }

    @Test
    public void unsupportedVariantsAreRefusedNotGuessed() {
        byte[] movi = list("LIST", "movi", chunk("00dc", data(1, 10)));
        assertTrue(refused(list("RIFF", "AVI ", movi, movi)).startsWith("unsupported"));
        byte[] ebml = element("1a45dfa3");
        assertTrue(refused(cat(ebml, element("18538067", block("a3", 1, 6, hex("00 85"), data(1, 5)))))
                .startsWith("unsupported"));
        assertTrue(refused(cat(ebml, element("18538067", hex("1f43b675 ff"), block("a3", 1, 0, data(1, 5)))))
                .startsWith("unsupported"));
        byte[] ftyp = box("ftyp", new byte[8]);
        assertTrue(refused(cat(ftyp, box("moof", new byte[8]))).startsWith("unsupported"));
        assertTrue(refused(cat(ftyp, box("mdat"), box("mdat"))).startsWith("unsupported"));
        assertTrue(refused(cat(ftyp, box("stz2", new byte[12]))).startsWith("unsupported"));
        assertTrue(refused(cat(ftyp, box("tkhd", hex("01000000"), new byte[92]))).startsWith("unsupported"));
    }

    @Test
    public void containersWithoutTrackDataAreRefused() {
        refused(element("1a45dfa3", new byte[20]));
        refused(cat(element("1a45dfa3"), element("18538067", element("ec", new byte[20]))));
        refused(list("RIFF", "AVI ", list("LIST", "movi")));
        refused(cat(box("ftyp", new byte[8]), box("mdat")));
        // data that belongs to no track could not be rebuilt
        refused(cat(box("ftyp", new byte[8]), box("mdat", data(1, 50))));
    }

    /** A sample cut at any byte must be refused, except where what is left is complete by itself. */
    @Test
    public void truncatedFilesAreRefused() {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            for (byte[] sample : List.of(SampleBytes.mkv(), SampleBytes.avi(), SampleBytes.mp4(true, null),
                    SampleBytes.mp4(false, null))) {
                for (int length = 0; length < sample.length; length += 7) {
                    refused(Arrays.copyOf(sample, length));
                }
                refused(cat(sample, new byte[1]));
            }
        });
    }

    /** Damaged files give an SRS or a refusal, nothing else, in limited time. */
    @Test
    public void damagedFilesNeverCrash() {
        Random random = new Random(137);
        List<byte[]> samples = List.of(SampleBytes.mkv(), SampleBytes.avi(), SampleBytes.mp4(true, null),
                SampleBytes.mp4(false, null));
        assertTimeoutPreemptively(Duration.ofSeconds(90), () -> {
            for (int i = 0; i < 6000; i++) {
                byte[] sample = samples.get(i % samples.size()).clone();
                for (int j = random.nextInt(3); j >= 0; j--) {
                    int value = switch (random.nextInt(4)) {
                        case 0 -> 0xff;
                        case 1 -> 0;
                        case 2 -> 1;
                        default -> random.nextInt(256);
                    };
                    int at = random.nextInt(sample.length);
                    int run = 1 + random.nextInt(8);
                    Arrays.fill(sample, at, Math.min(sample.length, at + run), (byte) value);
                }
                try {
                    byte[] srs = build(sample);
                    assertTrue(srs.length < sample.length + 64 * 1024);
                } catch (SampleException e) {
                    assertNotNull(e.getMessage());
                }
            }
        });
    }

    @Test
    public void hugeDeclaredSizesAreRefused() {
        byte[] ebml = element("1a45dfa3");
        // element, Segment and block sizes of 2^56 - 2
        String huge = "01fffffffffffffe";
        assertTrue(refused(cat(ebml, hex("18538067" + huge), new byte[50])).startsWith("truncated"));
        assertTrue(refused(cat(ebml, element("18538067", hex("ec" + huge)), new byte[50])).startsWith("truncated"));
        assertTrue(refused(cat(ebml, element("18538067", hex("a3" + huge)), new byte[50])).startsWith("truncated"));
        assertTrue(refused(list("RIFF", "AVI ", "JUNK".getBytes(), le(-1), new byte[50])).startsWith("truncated"));
        byte[] ftyp = box("ftyp", new byte[8]);
        assertTrue(refused(cat(ftyp, be(-1), "free".getBytes(), new byte[50])).startsWith("truncated"));
        assertTrue(refused(cat(ftyp, be(1), "free".getBytes(), hex("7fffffffffffffff"))).startsWith("truncated"));
        refused(cat(ftyp, be(1), "free".getBytes(), hex("ffffffffffffffff")));
        refused(cat(ftyp, be(1), "free".getBytes(), hex("0000000000000000")));
    }

    /** Tables that claim billions of entries, or billions of bytes per sample. */
    @Test
    public void craftedMp4TablesAreRefused() {
        byte[] ftyp = box("ftyp", new byte[8]);
        byte[] mdat = box("mdat", data(1, 100));
        byte[] stsc = box("stsc", be(0, 1, 1, 1, 1));
        byte[] stco = box("stco", be(0, 1, 24));
        byte[] one = box("stsz", be(0, 100, 1));
        byte[][] bad = {
                track(1, box("stsz", be(0, 0, -1)), stsc, stco),
                track(1, box("stsz", be(0, -1, -1)), stsc, stco),
                track(1, box("stsz", be(0, 1, -1)), stsc, stco),
                track(1, one, box("stsc", be(0, -1)), stco),
                track(1, one, stsc, box("stco", be(0, -1))),
                track(1, one, stsc, box("co64", be(0, 0x20000000))),
                track(1, one, stsc, box("co64", be(0, 1, -1, -1))),
                track(1, one, stsc, box("stco", be(0, 1, -1))),
                track(1, one, box("stsc", be(0, 1, 5, 1, 1)), stco),
                track(1, box("stsz"), stsc, stco),
                track(1, one, stsc, new byte[0]),
                track(1, cat(one, one), stsc, stco),
                cat(track(1, one, stsc, stco), track(1, one, stsc, stco)),
        };
        for (int i = 0; i < bad.length; i++) {
            byte[] sample = cat(ftyp, mdat, box("moov", bad[i]));
            int n = i;
            assertThrows(SampleException.class, () -> build(sample), () -> "case " + n);
        }
        // the same with good tables works, so the cases above fail for their own reason
        assertDoesNotThrow(() -> build(cat(ftyp, mdat, box("moov", track(1, one, stsc, stco)))));
    }

    @Test
    public void deepNestingUsesNoStack() {
        // 100,000 block groups, lists and boxes inside each other
        int depth = 100_000;
        byte[] ebml = element("1a45dfa3");
        byte[] mkv = new byte[depth * 5];
        byte[] avi = new byte[depth * 12];
        byte[] mp4 = new byte[depth * 8];
        for (int i = 0; i < depth; i++) {
            System.arraycopy(cat(hex("a0"), hex(String.format("%08x", 0x10000000 | (depth - i - 1) * 5))), 0,
                    mkv, i * 5, 5);
            System.arraycopy(cat("LIST".getBytes(), le((depth - i) * 12 - 8), "rec ".getBytes()), 0, avi, i * 12, 12);
            System.arraycopy(cat(be((depth - i) * 8), "trak".getBytes()), 0, mp4, i * 8, 8);
        }
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            assertEquals("no track data", refused(cat(ebml, element("18538067", mkv))));
            assertEquals("no media data", refused(list("RIFF", "AVI ", avi)));
            assertEquals("no media data", refused(cat(box("ftyp", new byte[8]), mp4)));
        });
    }

    @Test
    public void containerDataAndTracksAreLimited() {
        byte[] ebml = element("1a45dfa3");
        byte[] big = new byte[SrrProtocol.MAX_SRS_BYTES];
        assertTrue(refused(cat(ebml, element("18538067", element("ec", big)))).contains("container data"));
        // millions of empty elements end at the same limit
        byte[] empty = new byte[SrrProtocol.MAX_SRS_BYTES + 2];
        for (int i = 0; i < empty.length; i += 2) {
            empty[i] = (byte) 0xec;
            empty[i + 1] = (byte) 0x80;
        }
        assertTrue(refused(cat(ebml, element("18538067", empty))).contains("container data"));
        // a Xiph frame size that never ends
        byte[] endless = new byte[SrrProtocol.MAX_SRS_BYTES + 100];
        Arrays.fill(endless, (byte) 0xff);
        assertTrue(refused(cat(ebml, element("18538067", block("a3", 1, 2, hex("01"), endless))))
                .contains("container data"));

        byte[][] tracks = new byte[SrrProtocol.MAX_SAMPLE_TRACKS + 1][];
        for (int i = 0; i < tracks.length; i++) {
            tracks[i] = element("d7", hex(String.format("%04x", i + 1)));
        }
        assertTrue(refused(cat(ebml, element("18538067", tracks))).contains("tracks"));
    }

    @Test
    public void samplesAboveTheSizeLimitAreNotRead() {
        byte[] sample = SampleBytes.mkv();
        assertDoesNotThrow(() -> build(sample, sample.length));
        assertTrue(assertThrows(SampleException.class, () -> build(sample, sample.length - 1)).getMessage()
                .startsWith("too large"));
        assertThrows(SampleException.class, () -> build(sample, -1));
    }

    @Test
    public void elementSizes() {
        assertArrayEquals(hex("80"), MkvSample.vint(0));
        assertArrayEquals(hex("fe"), MkvSample.vint(126));
        // 0xff would mean "unknown size"
        assertArrayEquals(hex("407f"), MkvSample.vint(127));
        assertArrayEquals(hex("7ffe"), MkvSample.vint(16382));
        assertArrayEquals(hex("203fff"), MkvSample.vint(16383));
    }
}
