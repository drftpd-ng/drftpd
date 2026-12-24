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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.drftpd.srr.master.SrrBuilderTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** The SRR file over the tries of one automatic build: written early, then only ever replaced by a better one. */
public class SrrFileTest {

    private static final Map<String, byte[]> SRS = Map.of("Sample/a.srs", new byte[]{1});

    @TempDir
    Path tmp;

    private Path target;
    private SrrFile file;
    private final SrrBuilder builder = builder("samples.enabled", "true");
    private final FakeSource source = release();

    @BeforeEach
    public void setUp() {
        target = tmp.resolve("srr/MOVIES/rel.srr");
        file = new SrrFile(target, false);
        sample(source, "Sample/a.mkv", SampleResult.ok(new byte[]{1}));
        source.offline = Set.of("Sample/a.mkv");
    }

    private BuildResult attempt(boolean last) {
        return file.attempt(builder, source, last);
    }

    private void assertOnDisk(Map<String, byte[]> samples) throws IOException {
        assertArrayEquals(srr(release(), samples), Files.readAllBytes(target));
        try (var files = Files.list(target.getParent())) {
            assertEquals(List.of(target), files.toList(), "no temporary file is left");
        }
    }

    /** Written without the sample, and waiting for it. */
    private void firstAttempt() throws IOException {
        BuildResult r = attempt(false);
        assertEquals(BuildResult.Status.BUILT, r.getStatus());
        assertNotNull(r.getDraft());
        assertOnDisk(Map.of());
    }

    @Test
    public void withoutMissingSamplesOneAttemptIsEnough() throws IOException {
        source.offline = Set.of();
        BuildResult r = attempt(false);
        assertEquals(BuildResult.Status.BUILT, r.getStatus());
        assertNull(r.getDraft());
        assertOnDisk(SRS);
    }

    @Test
    public void writtenAtOnceAndReplacedWhenTheSampleIsThere() throws IOException {
        firstAttempt();
        assertEquals(BuildResult.Status.RETRY, attempt(false).getStatus());
        assertOnDisk(Map.of());
        source.offline = Set.of();
        assertEquals(BuildResult.Status.BUILT, attempt(false).getStatus());
        assertOnDisk(SRS);
    }

    @Test
    public void theLastAttemptWritesTheSamplesItHas() throws IOException {
        sample(source, "Sample/b.mkv", SampleResult.busy("busy"));
        firstAttempt();
        source.offline = Set.of();
        assertEquals(BuildResult.Status.RETRY, attempt(false).getStatus());
        assertOnDisk(Map.of());
        assertEquals(BuildResult.Status.BUILT, attempt(true).getStatus());
        assertOnDisk(SRS);
    }

    @Test
    public void nothingThatGoesWrongLaterTouchesTheFile() throws IOException {
        firstAttempt();
        assertEquals(BuildResult.Status.KEPT, attempt(true).getStatus());
        assertOnDisk(Map.of());

        source.nuked = true;
        assertEquals(BuildResult.Status.KEPT, attempt(false).getStatus());
        source.nuked = false;

        source.samples.put("Sample/a.mkv", SampleResult.noData("truncated"));
        source.offline = Set.of();
        assertEquals(BuildResult.Status.KEPT, attempt(false).getStatus());

        // wiped, and a slave offline or a volume gone
        source.files.remove("rel.nfo");
        source.offline = Set.of("rel.r00");
        assertEquals(BuildResult.Status.RETRY, attempt(false).getStatus());
        assertEquals(BuildResult.Status.KEPT, attempt(true).getStatus());
        source.files.clear();
        assertEquals(BuildResult.Status.KEPT, attempt(false).getStatus());
        assertOnDisk(Map.of());
    }

    @Test
    public void aFileChangedBySomebodyElseIsLeftAloneWithoutAskingSlaves() throws IOException {
        firstAttempt();
        source.offline = Set.of();
        source.requests.clear();
        Files.write(target, new byte[]{9});
        assertEquals(BuildResult.Status.KEPT, attempt(false).getStatus());
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(target));
        Files.delete(target);
        assertEquals(BuildResult.Status.KEPT, attempt(false).getStatus());
        assertFalse(Files.exists(target));
        assertTrue(source.requests.isEmpty());
    }

    @Test
    public void anAutomaticBuildNeverOverwritesAFileThatAppearedMeanwhile() throws IOException {
        source.offline = Set.of("rel.r01");
        assertEquals(BuildResult.Status.RETRY, attempt(false).getStatus());
        // SITE SRR or an admin
        Files.createDirectories(target.getParent());
        Files.write(target, new byte[]{9});
        source.offline = Set.of();
        source.requests.clear();
        assertEquals(BuildResult.Status.KEPT, attempt(false).getStatus());
        assertTrue(source.requests.isEmpty());
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(target));

        // SITE SRR
        assertEquals(BuildResult.Status.BUILT, new SrrFile(target, true).attempt(builder, source, true).getStatus());
        assertOnDisk(SRS);
    }

    @Test
    public void aFileThatAppearsDuringTheBuildIsKeptToo() throws IOException {
        source.real = (path, maxBytes) -> {
            Files.createDirectories(target.getParent());
            Files.write(target, new byte[]{9});
            return SampleResult.ok(new byte[]{1});
        };
        source.offline = Set.of();
        assertEquals(BuildResult.Status.KEPT, attempt(false).getStatus());
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(target));
    }

    @Test
    public void draftsAreLimitedByTheirSize() throws IOException {
        // the stored files, the headers and a sample that is already there
        source.files.put("rel.nfo", new byte[100_000]);
        source.headers.put("rel.rar", new RarVolumeHeaders(RarVolumeHeaders.Status.OK, "rel.rar", 100,
                new byte[200_000], false));
        sample(source, "Sample/b.mkv", SampleResult.ok(new byte[300_000]));
        SrrFile other = new SrrFile(tmp.resolve("other.srr"), false);
        assertEquals(0, file.draftBytes());
        assertNotNull(attempt(false).getDraft());
        assertNotNull(other.attempt(builder, source, false).getDraft());
        long bytes = file.draftBytes();
        assertTrue(bytes > 600_000 && bytes < 610_000, bytes + " bytes");

        DraftBudget budget = new DraftBudget(2 * bytes - 1);
        long held = budget.hold(file);
        assertEquals(bytes, held);
        assertEquals(bytes, file.draftBytes());
        assertEquals(0, budget.hold(other), "no room for a second one");
        assertEquals(0, other.draftBytes());

        // the room is there again, and the one without a draft still finishes
        budget.release(held);
        source.offline = Set.of();
        source.requests.clear();
        assertEquals(BuildResult.Status.BUILT, other.attempt(builder, source, false).getStatus());
        assertTrue(source.requests.contains("rar:rel.rar"));
        assertEquals(bytes, budget.hold(file));
        assertEquals(0, new DraftBudget(bytes - 1).hold(file));
        assertEquals(0, file.draftBytes());
    }

    @Test
    public void withoutTheDraftEverythingIsReadAgain() throws IOException {
        firstAttempt();
        file.forgetDraft();
        source.offline = Set.of();
        source.requests.clear();
        assertEquals(BuildResult.Status.BUILT, attempt(false).getStatus());
        assertTrue(source.requests.contains("rar:rel.rar"));
        assertOnDisk(SRS);
    }

    @Test
    public void anOfflineVolumeStillMeansRetryWithNothingWritten() {
        source.offline = Set.of("rel.r01");
        assertEquals(BuildResult.Status.RETRY, attempt(false).getStatus());
        assertEquals(BuildResult.Status.RETRY, attempt(true).getStatus());
        assertFalse(Files.exists(target));
    }
}
