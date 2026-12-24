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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.srr.common.RarVolumeHeaders;
import org.drftpd.srr.common.SampleResult;
import org.drftpd.srr.common.SrrProtocol;
import org.drftpd.srr.common.SrrWriter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Builds the SRR file of one release: stored files first (SFV, NFO, ...), then one SRR RAR File Block per volume
 * followed by the header blocks the slave returned for it, in volume order. With samples.enabled, an SRS file per
 * sample is one of the stored files.
 */
public class SrrBuilder {
    private static final Logger logger = LogManager.getLogger(SrrBuilder.class);

    /** File names worth asking a slave for; the slave decides by content. */
    private static final Set<String> SAMPLE_EXTENSIONS = Set.of("mkv", "mp4", "m4v", "avi");
    /** Samples read per release, so that a directory full of videos does not keep a slave busy. */
    static final int MAX_SAMPLES = 4;

    private final SrrConfig _config;
    private final String _appName;

    /**
     * The application name written in the SRR header. {@code display} is the version display string,
     * which already starts with the product name ("DrFTPD 4.0.13-SNAPSHOT (abc1234)"), so the product
     * name is only added when it is missing.
     */
    static String appName(String display) {
        return display.startsWith("DrFTPD") ? display : "DrFTPD " + display;
    }

    public SrrBuilder(SrrConfig config, String appName) {
        _config = config;
        _appName = appName;
    }

    /** Builds with what is there: a sample whose slave is offline is left out. */
    public BuildResult build(ReleaseSource source) {
        return build(source, false);
    }

    /**
     * @param waitForSamples true to ask for a retry when the slave holding a sample is offline or busy, false to
     *                       leave that sample out
     */
    public BuildResult build(ReleaseSource source, boolean waitForSamples) {
        try {
            return doBuild(source, waitForSamples);
        } catch (SlaveOfflineException e) {
            return BuildResult.of(BuildResult.Status.RETRY, e.getMessage());
        } catch (IOException | RuntimeException e) {
            return BuildResult.of(BuildResult.Status.FAILED, e.getMessage());
        }
    }

    private BuildResult doBuild(ReleaseSource source, boolean waitForSamples) throws IOException {
        if (source.isNuked()) {
            return BuildResult.of(BuildResult.Status.SKIPPED_NUKED, source.getPath() + " is nuked");
        }
        Map<String, Long> files = source.getFiles();
        List<String> sfvs = new ArrayList<>();
        for (String name : files.keySet()) {
            if (name.toLowerCase(Locale.ROOT).endsWith(".sfv")) {
                sfvs.add(name);
            }
        }
        if (sfvs.isEmpty()) {
            return BuildResult.of(BuildResult.Status.NO_SFV, "no SFV in " + source.getPath());
        }
        if (sfvs.size() > 1) {
            return BuildResult.of(BuildResult.Status.FAILED, "more than one SFV in " + source.getPath());
        }

        // Stored files, sorted by name so that a rebuild gives the same file
        Map<String, byte[]> stored = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, Long> file : files.entrySet()) {
            String name = file.getKey();
            if (!_config.isStored(name)) {
                continue;
            }
            if (file.getValue() > _config.getStoredMaxBytes()) {
                if (sfvs.contains(name)) {
                    return BuildResult.of(BuildResult.Status.FAILED, "SFV " + name + " is above stored.max_kb");
                }
                logger.info("SRR: not storing {}/{}, {} bytes is above stored.max_kb", source.getPath(), name,
                        file.getValue());
                continue;
            }
            stored.put(name, source.fetchStoredFile(name, _config.getStoredMaxBytes()));
        }

        List<String> volumes = VolumeOrder.order(VolumeOrder.parseSfv(stored.get(sfvs.get(0))));
        if (volumes.isEmpty()) {
            return BuildResult.of(BuildResult.Status.NO_RAR, "no RAR volume listed in " + sfvs.get(0));
        }
        for (String volume : volumes) {
            if (!files.containsKey(volume)) {
                return BuildResult.of(BuildResult.Status.FAILED, "volume " + volume + " listed in the SFV is missing");
            }
        }

        List<RarVolumeHeaders> headers = new ArrayList<>();
        for (String volume : volumes) {
            RarVolumeHeaders h = source.fetchRarHeaders(volume);
            switch (h.getStatus()) {
                case RAR5:
                    return BuildResult.of(BuildResult.Status.SKIPPED_RAR5, source.getPath()
                            + " uses RAR 5 volumes (" + volume + "), not supported yet");
                case NOT_RAR:
                    return BuildResult.of(BuildResult.Status.FAILED, volume + " is not a RAR volume");
                default:
                    headers.add(h);
            }
        }

        String summary = volumes.size() + " volumes, " + stored.size() + " stored files";
        if (_config.isSamples()) {
            Map<String, byte[]> samples = fetchSamples(source, waitForSamples);
            if (!samples.isEmpty()) {
                Map<String, byte[]> all = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                all.putAll(stored);
                all.putAll(samples);
                try {
                    return BuildResult.built(assemble(all, volumes, headers),
                            summary + ", " + samples.size() + " samples");
                } catch (IllegalArgumentException e) {
                    // e.g. the SRR would be too large: samples never cost us the SRR itself
                    logger.warn("SRR: {}: samples left out: {}", source.getPath(), e.getMessage());
                }
            }
        }
        return BuildResult.built(assemble(stored, volumes, headers), summary);
    }

    private byte[] assemble(Map<String, byte[]> stored, List<String> volumes, List<RarVolumeHeaders> headers) {
        SrrWriter writer = new SrrWriter(_appName);
        for (Map.Entry<String, byte[]> file : stored.entrySet()) {
            writer.storedFile(file.getKey(), file.getValue());
        }
        for (int i = 0; i < volumes.size(); i++) {
            writer.rarVolume(volumes.get(i), headers.get(i).getBlocks(), headers.get(i).isRecoveryRemoved());
        }
        return writer.toByteArray();
    }

    /**
     * @return SRS files by their name in the SRR ("Sample/x.srs"). A sample without usable data is logged and left out.
     * @throws SlaveOfflineException only with waitForSamples
     */
    private Map<String, byte[]> fetchSamples(ReleaseSource source, boolean waitForSamples)
            throws SlaveOfflineException {
        Map<String, byte[]> result = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, Long> files;
        try {
            files = new TreeMap<>(source.getSampleFiles());
        } catch (IOException e) {
            logger.info("SRR: {}: cannot list the samples: {}", source.getPath(), e.getMessage());
            return result;
        }
        int asked = 0;
        for (Map.Entry<String, Long> file : files.entrySet()) {
            String path = file.getKey();
            int dot = path.lastIndexOf('.');
            if (dot < 0 || !SAMPLE_EXTENSIONS.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT))) {
                continue;
            }
            String srsName = path.substring(0, dot) + ".srs";
            String reason;
            if (file.getValue() > _config.getSamplesMaxBytes()) {
                reason = file.getValue() + " bytes is above samples.max_mb";
            } else if (result.containsKey(srsName)) {
                reason = "there is already a " + srsName;
            } else if (++asked > MAX_SAMPLES) {
                reason = "more than " + MAX_SAMPLES + " samples";
            } else {
                try {
                    SampleResult sample = source.fetchSample(path, _config.getSamplesMaxBytes());
                    if (sample.getStatus() == SampleResult.Status.BUSY) {
                        throw new SlaveOfflineException(path + ": " + sample.getReason());
                    }
                    reason = sample.getReason();
                    if (sample.getStatus() == SampleResult.Status.OK) {
                        if (sample.getSrs().length <= SrrProtocol.MAX_SRS_BYTES) {
                            result.put(srsName, sample.getSrs());
                            continue;
                        }
                        reason = "the slave sent too much data";
                    }
                } catch (SlaveOfflineException e) {
                    if (waitForSamples) {
                        throw e;
                    }
                    reason = e.getMessage();
                } catch (IOException e) {
                    reason = e.getMessage();
                }
            }
            logger.info("SRR: no sample data for {}/{}: {}", source.getPath(), path, reason);
        }
        return result;
    }
}
