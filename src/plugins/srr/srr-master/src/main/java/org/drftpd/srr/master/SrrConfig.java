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

import org.drftpd.srr.common.SrrProtocol;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Settings from srr.conf. Invalid values throw {@link IllegalArgumentException}: the plugin then builds nothing
 * (fails closed) until the file is fixed and reloaded.
 */
public final class SrrConfig {

    static final String DEFAULT_INCLUDE = "(?i).*\\.(nfo|sfv|jpg|png|cue|log|m3u)$";

    private final Set<String> _sections;
    private final Path _srrDir;
    private final int _delaySeconds;
    private final Pattern _storedInclude;
    private final int _storedMaxBytes;
    private final int _retryDelaySeconds;
    private final int _retryMax;
    private final boolean _samples;
    private final long _samplesMaxBytes;

    private SrrConfig(Set<String> sections, Path srrDir, int delaySeconds, Pattern storedInclude, int storedMaxBytes,
                      int retryDelaySeconds, int retryMax, boolean samples, long samplesMaxBytes) {
        _sections = sections;
        _srrDir = srrDir;
        _delaySeconds = delaySeconds;
        _storedInclude = storedInclude;
        _storedMaxBytes = storedMaxBytes;
        _retryDelaySeconds = retryDelaySeconds;
        _retryMax = retryMax;
        _samples = samples;
        _samplesMaxBytes = samplesMaxBytes;
    }

    public static SrrConfig parse(Properties cfg) {
        Set<String> sections = new LinkedHashSet<>();
        for (int i = 1; ; i++) {
            String section = cfg.getProperty("section." + i);
            if (section == null) {
                break;
            }
            section = section.trim();
            if (section.isEmpty()) {
                throw new IllegalArgumentException("section." + i + " is empty");
            }
            sections.add(section.toLowerCase(Locale.ROOT));
        }
        String dir = cfg.getProperty("srr.dir", "srr").trim();
        if (dir.isEmpty()) {
            throw new IllegalArgumentException("srr.dir is empty");
        }
        int delay = intValue(cfg, "build.delay.seconds", 30, 0, 86400);
        String include = cfg.getProperty("stored.include", DEFAULT_INCLUDE).trim();
        Pattern pattern;
        try {
            pattern = Pattern.compile(include);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("stored.include is not a valid regex: " + e.getDescription());
        }
        int maxKb = intValue(cfg, "stored.max_kb", 512, 1, SrrProtocol.MAX_STORED_FILE_BYTES / 1024);
        int retryDelay = intValue(cfg, "retry.delay.seconds", 300, 10, 86400);
        int retryMax = intValue(cfg, "retry.max", 12, 0, 1000);
        boolean samples = booleanValue(cfg, "samples.enabled", false);
        int samplesMaxMb = intValue(cfg, "samples.max_mb", 200, 1, (int) (SrrProtocol.MAX_SAMPLE_BYTES / 1048576));
        return new SrrConfig(Collections.unmodifiableSet(sections), Path.of(dir), delay, pattern, maxKb * 1024,
                retryDelay, retryMax, samples, samplesMaxMb * 1048576L);
    }

    private static boolean booleanValue(Properties cfg, String key, boolean def) {
        String value = cfg.getProperty(key);
        if (value == null) {
            return def;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false: " + value);
        };
    }

    private static int intValue(Properties cfg, String key, int def, int min, int max) {
        String value = cfg.getProperty(key);
        if (value == null) {
            return def;
        }
        int v;
        try {
            v = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " is not a number: " + value);
        }
        if (v < min || v > max) {
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max + ": " + v);
        }
        return v;
    }

    /** @return true if SRRs are built automatically after a race in this section */
    public boolean isAutoSection(String sectionName) {
        return sectionName != null && _sections.contains(sectionName.toLowerCase(Locale.ROOT));
    }

    public Set<String> getSections() {
        return _sections;
    }

    public Path getSrrDir() {
        return _srrDir;
    }

    public int getDelaySeconds() {
        return _delaySeconds;
    }

    public boolean isStored(String fileName) {
        return fileName.toLowerCase(Locale.ROOT).endsWith(".sfv") || _storedInclude.matcher(fileName).matches();
    }

    public int getStoredMaxBytes() {
        return _storedMaxBytes;
    }

    public int getRetryDelaySeconds() {
        return _retryDelaySeconds;
    }

    public int getRetryMax() {
        return _retryMax;
    }

    /** @return true if an SRS file is built for the samples of a release */
    public boolean isSamples() {
        return _samples;
    }

    public long getSamplesMaxBytes() {
        return _samplesMaxBytes;
    }
}
