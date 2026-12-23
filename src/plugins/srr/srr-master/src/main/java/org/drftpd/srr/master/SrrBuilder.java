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
import org.drftpd.srr.common.SrrWriter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Builds the SRR file of one release: stored files first (SFV, NFO, ...), then one SRR RAR File Block per volume
 * followed by the header blocks the slave returned for it, in volume order.
 */
public class SrrBuilder {
    private static final Logger logger = LogManager.getLogger(SrrBuilder.class);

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

    public BuildResult build(ReleaseSource source) {
        try {
            return doBuild(source);
        } catch (SlaveOfflineException e) {
            return BuildResult.of(BuildResult.Status.RETRY, e.getMessage());
        } catch (IOException | RuntimeException e) {
            return BuildResult.of(BuildResult.Status.FAILED, e.getMessage());
        }
    }

    private BuildResult doBuild(ReleaseSource source) throws IOException {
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

        SrrWriter writer = new SrrWriter(_appName);
        for (Map.Entry<String, byte[]> file : stored.entrySet()) {
            writer.storedFile(file.getKey(), file.getValue());
        }
        for (int i = 0; i < volumes.size(); i++) {
            writer.rarVolume(volumes.get(i), headers.get(i).getBlocks(), headers.get(i).isRecoveryRemoved());
        }
        return BuildResult.built(writer.toByteArray(), volumes.size() + " volumes, " + stored.size()
                + " stored files");
    }
}
