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
package org.drftpd.srr.master;

import org.drftpd.srr.common.RarVolumeHeaders;
import org.drftpd.srr.common.SampleResult;
import org.drftpd.srr.common.SrrProtocol;
import org.drftpd.srr.common.SrrWriter;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class SrrBuilderTest {

    private static final String SFV = "; comment\r\nrel.r00 00000001\r\nrel.r01 00000002\r\nrel.rar 00000003\r\n";

    /** In-memory release: file contents, plus per-volume header results. */
    static class FakeSource implements ReleaseSource {
        final Map<String, byte[]> files = new LinkedHashMap<>();
        final Map<String, RarVolumeHeaders> headers = new HashMap<>();
        final List<String> requests = new ArrayList<>();
        final Map<String, Long> sampleSizes = new LinkedHashMap<>();
        final Map<String, SampleResult> samples = new HashMap<>();
        boolean nuked;
        Set<String> offline = Set.of();
        /** Asked for the samples instead of the map above, if set. */
        RealSample real;

        interface RealSample {
            SampleResult fetch(String path, long maxBytes) throws IOException;
        }

        @Override
        public String getPath() {
            return "/MOVIES/rel";
        }

        @Override
        public boolean isNuked() {
            return nuked;
        }

        @Override
        public Map<String, Long> getFiles() {
            Map<String, Long> sizes = new LinkedHashMap<>();
            files.forEach((k, v) -> sizes.put(k, (long) v.length));
            return sizes;
        }

        @Override
        public byte[] fetchStoredFile(String name, int maxBytes) throws IOException {
            requests.add("stored:" + name);
            if (offline.contains(name)) {
                throw new SlaveOfflineException("offline " + name);
            }
            return files.get(name);
        }

        @Override
        public RarVolumeHeaders fetchRarHeaders(String name) throws IOException {
            requests.add("rar:" + name);
            if (offline.contains(name)) {
                throw new SlaveOfflineException("offline " + name);
            }
            return headers.get(name);
        }

        @Override
        public Map<String, Long> getSampleFiles() {
            requests.add("samples");
            return sampleSizes;
        }

        @Override
        public SampleResult fetchSample(String path, long maxBytes) throws IOException {
            requests.add("sample:" + path);
            if (offline.contains(path)) {
                throw new SlaveOfflineException("offline " + path);
            }
            return real != null ? real.fetch(path, maxBytes) : samples.get(path);
        }
    }

    static FakeSource release() {
        FakeSource s = new FakeSource();
        s.files.put("rel.sfv", SFV.getBytes(StandardCharsets.ISO_8859_1));
        s.files.put("rel.nfo", "NFO".getBytes(StandardCharsets.ISO_8859_1));
        s.files.put("rel.mkv.sample", new byte[10]);
        for (String v : new String[]{"rel.r00", "rel.r01", "rel.rar"}) {
            s.files.put(v, new byte[100]);
            s.headers.put(v, new RarVolumeHeaders(RarVolumeHeaders.Status.OK, v, 100,
                    ("[" + v + "]").getBytes(StandardCharsets.ISO_8859_1), v.equals("rel.r00")));
        }
        return s;
    }

    static SrrBuilder builder(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i < kv.length; i += 2) {
            p.setProperty(kv[i], kv[i + 1]);
        }
        return new SrrBuilder(SrrConfig.parse(p), "test");
    }

    @Test
    public void buildsStoredFilesThenVolumesInVolumeOrder() {
        FakeSource s = release();
        BuildResult r = builder().build(s);
        assertEquals(BuildResult.Status.BUILT, r.getStatus(), r.getMessage());
        byte[] expected = new SrrWriter("test")
                .storedFile("rel.nfo", s.files.get("rel.nfo"))
                .storedFile("rel.sfv", s.files.get("rel.sfv"))
                .rarVolume("rel.rar", "[rel.rar]".getBytes(StandardCharsets.ISO_8859_1), false)
                .rarVolume("rel.r00", "[rel.r00]".getBytes(StandardCharsets.ISO_8859_1), true)
                .rarVolume("rel.r01", "[rel.r01]".getBytes(StandardCharsets.ISO_8859_1), false)
                .toByteArray();
        assertArrayEquals(expected, r.getSrr());
        assertFalse(s.requests.contains("stored:rel.mkv.sample"));
    }

    static byte[] srr(FakeSource s, Map<String, byte[]> samples) {
        SrrWriter w = new SrrWriter("test")
                .storedFile("rel.nfo", s.files.get("rel.nfo"))
                .storedFile("rel.sfv", s.files.get("rel.sfv"));
        samples.forEach(w::storedFile);
        return w.rarVolume("rel.rar", "[rel.rar]".getBytes(StandardCharsets.ISO_8859_1), false)
                .rarVolume("rel.r00", "[rel.r00]".getBytes(StandardCharsets.ISO_8859_1), true)
                .rarVolume("rel.r01", "[rel.r01]".getBytes(StandardCharsets.ISO_8859_1), false)
                .toByteArray();
    }

    static void sample(FakeSource s, String path, SampleResult result) {
        s.sampleSizes.put(path, 1000L);
        s.samples.put(path, result);
    }

    @Test
    public void samplesAreOffByDefault() {
        FakeSource s = release();
        sample(s, "Sample/rel.mkv", SampleResult.ok(new byte[]{1}));
        BuildResult r = builder().build(s);
        assertArrayEquals(srr(s, Map.of()), r.getSrr());
        assertEquals("3 volumes, 2 stored files", r.getMessage());
        assertFalse(s.requests.contains("samples"));
    }

    @Test
    public void sampleDataIsStoredUnderItsPath() {
        FakeSource s = release();
        sample(s, "Sample/rel-sample.mkv", SampleResult.ok(new byte[]{1, 2, 3}));
        s.sampleSizes.put("Sample/rel.jpg", 10L);
        s.sampleSizes.put("Sample/noextension", 10L);
        BuildResult r = builder("samples.enabled", "true").build(s);
        assertArrayEquals(srr(s, Map.of("Sample/rel-sample.srs", new byte[]{1, 2, 3})), r.getSrr());
        assertEquals("3 volumes, 2 stored files, 1 samples", r.getMessage());
        assertFalse(s.requests.contains("sample:Sample/rel.jpg"));
    }

    @Test
    public void unusableSamplesNeverCostTheSrr() {
        FakeSource s = release();
        sample(s, "Sample/a.mkv", SampleResult.noData("truncated"));
        s.sampleSizes.put("Sample/c.mkv", 201L * 1024 * 1024);
        sample(s, "Sample/d.mkv", SampleResult.ok(new byte[SrrProtocol.MAX_SRS_BYTES + 1]));
        BuildResult r = builder("samples.enabled", "true").build(s);
        assertEquals(BuildResult.Status.BUILT, r.getStatus());
        assertArrayEquals(srr(s, Map.of()), r.getSrr());
        assertFalse(s.requests.contains("sample:Sample/c.mkv"));
    }

    @Test
    public void aMissingSampleIsAddedLaterWithoutReadingTheRestAgain() {
        FakeSource s = release();
        sample(s, "Sample/a.mkv", SampleResult.ok(new byte[]{1}));
        sample(s, "Sample/b.mkv", SampleResult.busy("busy"));
        sample(s, "Sample/c.mkv", SampleResult.ok(new byte[]{3}));
        sample(s, "Sample/d.mkv", SampleResult.noData("truncated"));
        s.offline = Set.of("Sample/c.mkv");
        SrrBuilder b = builder("samples.enabled", "true");
        BuildResult first = b.build(s);
        assertEquals(BuildResult.Status.BUILT, first.getStatus());
        assertArrayEquals(srr(s, Map.of("Sample/a.srs", new byte[]{1})), first.getSrr());
        assertEquals("3 volumes, 2 stored files, 1 samples, 2 samples missing (Sample/b.mkv: busy; "
                + "Sample/c.mkv: offline Sample/c.mkv)", first.getMessage());

        s.offline = Set.of();
        sample(s, "Sample/b.mkv", SampleResult.ok(new byte[]{2}));
        s.requests.clear();
        BuildResult second = b.build(s, first.getDraft());
        assertEquals(List.of("samples", "sample:Sample/b.mkv", "sample:Sample/c.mkv"), s.requests);
        assertNull(second.getDraft());
        Map<String, byte[]> all = new java.util.TreeMap<>(Map.of("Sample/a.srs", new byte[]{1},
                "Sample/b.srs", new byte[]{2}, "Sample/c.srs", new byte[]{3}));
        assertArrayEquals(srr(s, all), second.getSrr());
    }

    @Test
    public void aDraftOfOtherFilesIsNotUsed() {
        FakeSource s = release();
        sample(s, "Sample/a.mkv", SampleResult.busy("busy"));
        SrrBuilder b = builder("samples.enabled", "true");
        SrrDraft draft = b.build(s).getDraft();
        s.files.put("rel.nfo", "OTHER".getBytes(StandardCharsets.ISO_8859_1));
        assertArrayEquals(srr(s, Map.of()), b.build(s, draft).getSrr());
    }

    @Test
    public void numberOfSamplesIsLimitedAndNamesAreUnique() {
        FakeSource s = release();
        sample(s, "Sample/0.avi", SampleResult.ok(new byte[]{1}));
        sample(s, "Sample/0.mkv", SampleResult.ok(new byte[]{2}));
        for (int i = 1; i < 10; i++) {
            sample(s, "Sample/" + i + ".mkv", SampleResult.ok(new byte[]{1}));
        }
        BuildResult r = builder("samples.enabled", "true").build(s);
        assertEquals(BuildResult.Status.BUILT, r.getStatus());
        assertFalse(s.requests.contains("sample:Sample/0.mkv"));
        assertEquals(SrrBuilder.MAX_SAMPLES, s.requests.stream().filter(q -> q.startsWith("sample:")).count());
    }

    @Test
    public void nukedReleaseIsSkippedWithoutAskingSlaves() {
        FakeSource s = release();
        s.nuked = true;
        assertEquals(BuildResult.Status.SKIPPED_NUKED, builder().build(s).getStatus());
        assertTrue(s.requests.isEmpty());
    }

    @Test
    public void rar5ReleaseIsSkippedAtTheFirstVolume() {
        FakeSource s = release();
        s.headers.put("rel.rar", RarVolumeHeaders.unsupported(RarVolumeHeaders.Status.RAR5, "rel.rar", 100));
        BuildResult r = builder().build(s);
        assertEquals(BuildResult.Status.SKIPPED_RAR5, r.getStatus());
        assertNull(r.getSrr());
        assertFalse(s.requests.contains("rar:rel.r00"));
    }

    @Test
    public void offlineSlaveMeansRetry() {
        FakeSource s = release();
        s.offline = Set.of("rel.r01");
        assertEquals(BuildResult.Status.RETRY, builder().build(s).getStatus());
        s.offline = Set.of("rel.nfo");
        assertEquals(BuildResult.Status.RETRY, builder().build(s).getStatus());
    }

    @Test
    public void slaveErrorFails() {
        FakeSource s = new FakeSource() {
            @Override
            public RarVolumeHeaders fetchRarHeaders(String name) throws IOException {
                throw new IOException("rel.r00: truncated block");
            }
        };
        s.files.putAll(release().files);
        BuildResult r = builder().build(s);
        assertEquals(BuildResult.Status.FAILED, r.getStatus());
        assertTrue(r.getMessage().contains("truncated"));
    }

    @Test
    public void missingVolumeFails() {
        FakeSource s = release();
        s.files.remove("rel.r01");
        assertEquals(BuildResult.Status.FAILED, builder().build(s).getStatus());
    }

    @Test
    public void notRarFails() {
        FakeSource s = release();
        s.headers.put("rel.r00", RarVolumeHeaders.unsupported(RarVolumeHeaders.Status.NOT_RAR, "rel.r00", 100));
        assertEquals(BuildResult.Status.FAILED, builder().build(s).getStatus());
    }

    @Test
    public void noSfvNoRarAndTwoSfvs() {
        FakeSource s = release();
        s.files.remove("rel.sfv");
        assertEquals(BuildResult.Status.NO_SFV, builder().build(s).getStatus());

        s = release();
        s.files.put("rel.sfv", "01.mp3 00000001\n".getBytes(StandardCharsets.ISO_8859_1));
        assertEquals(BuildResult.Status.NO_RAR, builder().build(s).getStatus());

        s = release();
        s.files.put("other.sfv", SFV.getBytes(StandardCharsets.ISO_8859_1));
        assertEquals(BuildResult.Status.FAILED, builder().build(s).getStatus());
    }

    @Test
    public void storedFilesAboveTheLimitAreLeftOut() {
        FakeSource s = release();
        s.files.put("rel.nfo", new byte[2048]);
        BuildResult r = builder("stored.max_kb", "1").build(s);
        assertEquals(BuildResult.Status.BUILT, r.getStatus());
        assertFalse(s.requests.contains("stored:rel.nfo"));

        s = release();
        s.files.put("rel.sfv", (SFV + ";" + "x".repeat(2048)).getBytes(StandardCharsets.ISO_8859_1));
        assertEquals(BuildResult.Status.FAILED, builder("stored.max_kb", "1").build(s).getStatus());
    }
}
