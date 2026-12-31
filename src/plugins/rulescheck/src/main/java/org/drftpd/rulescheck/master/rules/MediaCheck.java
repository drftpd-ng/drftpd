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

import org.drftpd.mediainfo.common.MediaInfoValues;
import org.drftpd.mediainfo.common.MediaInfoValues.Hdr;
import org.drftpd.mediainfo.master.AudioLanguageRule;
import org.drftpd.rulescheck.master.rules.MediaFiles.MediaFile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;

/**
 * The media.* check types: the tags of the name against what mediainfo found in a file. Data that is missing or not
 * understood gives no result, never a failure. A name without any of the tags of a rule passes, it claims nothing.
 */
public non-sealed interface MediaCheck extends Check {

    Outcome check(ParsedName name, MediaFile media);

    /**
     * Runs the check on every media file of the release. It fails only when every file fails: files that contradict each
     * other (the sample passes, an extra does not), or one that nothing is known about, give no result.
     */
    default Outcome checkAll(ParsedName name, MediaFiles media) {
        if (media.files().isEmpty()) {
            return Outcome.unknown("no media data");
        }
        Outcome passed = null;
        Outcome failed = null;
        Outcome unknown = null;
        for (MediaFile file : media.files()) {
            Outcome outcome = check(name, file);
            switch (outcome.status()) {
                case PASS -> passed = outcome;
                case FAIL -> failed = failed == null ? outcome : failed;
                case UNKNOWN -> unknown = unknown == null ? outcome : unknown;
            }
        }
        if (passed != null && failed != null) {
            return Outcome.unknown("not the same in every media file (" + failed.detail() + ")");
        }
        String doubt = unknown != null ? unknown.detail() : media.uncertain();
        if (failed != null && doubt != null) {
            return Outcome.unknown("not known for every media file: " + doubt + " (" + failed.detail() + ")");
        }
        return failed != null ? failed : passed != null ? passed : unknown;
    }

    /**
     * The tags of a rule ({@code map=<tag>:<value>}), by {@link #key}.
     */
    record TagMap<T>(Map<String, T> values) {

        static String key(String tag) {
            return String.join(".", NameParser.split(tag)).toLowerCase(Locale.ROOT);
        }

        /** @return the tags of this map that are in the name, as written there */
        Map<String, T> in(ParsedName name) {
            Map<String, T> found = new LinkedHashMap<>();
            for (ParsedName.Tag tag : name.tags()) {
                T value = values.get(key(tag.text()));
                if (value != null) {
                    found.put(tag.text(), value);
                }
            }
            return found;
        }
    }

    private static Outcome noAnchor() {
        return Outcome.unknown("the tags of the name cannot be told from the title");
    }

    /** @return the video stream, null if there is none or more than one */
    private static Map<String, String> video(MediaFile media) {
        return media.videos() != null && media.videos().size() == 1 ? media.videos().getFirst() : null;
    }

    private static Outcome noVideo() {
        return Outcome.unknown("not exactly one video stream");
    }

    private static Outcome missing(String field) {
        return Outcome.unknown("mediainfo gave no usable '" + field + "'");
    }

    record Size(int width, int height) {
    }

    /** media.resolution: the width or the height is the one of the tag, so cropped video passes */
    record Resolution(TagMap<Size> map) implements MediaCheck {
        @Override
        public Outcome check(ParsedName name, MediaFile media) {
            if (!name.anchorFound()) {
                return noAnchor();
            }
            Map<String, Size> tags = map.in(name);
            if (tags.isEmpty()) {
                return Outcome.PASS;
            }
            if (tags.size() > 1) {
                return Outcome.unknown("more than one resolution in the name: " + String.join(", ", tags.keySet()));
            }
            Map<String, String> video = video(media);
            if (video == null) {
                return noVideo();
            }
            OptionalInt width = MediaInfoValues.pixels(video.get("Width"));
            OptionalInt height = MediaInfoValues.pixels(video.get("Height"));
            Map.Entry<String, Size> tag = tags.entrySet().iterator().next();
            if ((width.isPresent() && width.getAsInt() == tag.getValue().width())
                    || (height.isPresent() && height.getAsInt() == tag.getValue().height())) {
                return Outcome.PASS;
            }
            if (width.isEmpty() || height.isEmpty()) {
                return missing(width.isEmpty() ? "Width" : "Height");
            }
            return Outcome.fail(tag.getKey() + ", but the video is " + width.getAsInt() + "x" + height.getAsInt());
        }
    }

    /** @param library text the writing library must have, null for any */
    record Codec(String format, String library) {
    }

    /** media.codec: the video format, and the library that wrote it when the tag names one */
    record Codecs(TagMap<Codec> map) implements MediaCheck {
        @Override
        public Outcome check(ParsedName name, MediaFile media) {
            if (!name.anchorFound()) {
                return noAnchor();
            }
            Map<String, Codec> tags = map.in(name);
            if (tags.isEmpty()) {
                return Outcome.PASS;
            }
            if (tags.size() > 1) {
                return Outcome.unknown("more than one codec in the name: " + String.join(", ", tags.keySet()));
            }
            Map<String, String> video = video(media);
            if (video == null) {
                return noVideo();
            }
            String tag = tags.keySet().iterator().next();
            Codec codec = tags.get(tag);
            String format = video.get("Format");
            if (format == null || format.isBlank()) {
                return missing("Format");
            }
            if (!format.trim().equalsIgnoreCase(codec.format())) {
                return Outcome.fail(tag + ", but the video is " + format);
            }
            if (codec.library() == null) {
                return Outcome.PASS;
            }
            String library = video.get("Writing library");
            if (library == null || library.isBlank()) {
                return missing("Writing library");
            }
            return library.toLowerCase(Locale.ROOT).contains(codec.library().toLowerCase(Locale.ROOT)) ? Outcome.PASS
                    : Outcome.fail(tag + ", but the video was written by " + library);
        }
    }

    /** The right side of the map of media.hdr */
    enum HdrTag {
        /** Any HDR */
        HDR(null), HDR10(Hdr.HDR10), HDR10PLUS(Hdr.HDR10_PLUS), DOLBYVISION(Hdr.DOLBY_VISION), HLG(Hdr.HLG);

        private final Hdr _format;

        HdrTag(Hdr format) {
            _format = format;
        }

        String configName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * media.hdr: the video has the HDR formats of the tags. Without {@code HDR format} (older mediainfo, or no HDR) only
     * the transfer characteristics tell something.
     */
    record HdrFormat(TagMap<HdrTag> map) implements MediaCheck {
        @Override
        public Outcome check(ParsedName name, MediaFile media) {
            if (!name.anchorFound()) {
                return noAnchor();
            }
            Map<String, HdrTag> tags = map.in(name);
            if (tags.isEmpty()) {
                return Outcome.PASS;
            }
            Map<String, String> video = video(media);
            if (video == null) {
                return noVideo();
            }
            Outcome result = Outcome.PASS;
            for (Map.Entry<String, HdrTag> tag : tags.entrySet()) {
                Outcome outcome = check(tag.getKey(), tag.getValue(), video);
                if (outcome.status() == Status.FAIL) {
                    return outcome;
                }
                if (outcome.status() == Status.UNKNOWN) {
                    result = outcome;
                }
            }
            return result;
        }

        private static Outcome check(String tag, HdrTag wanted, Map<String, String> video) {
            String text = video.get("HDR format");
            Set<Hdr> formats = MediaInfoValues.hdr(text);
            if (!formats.isEmpty()) {
                if (wanted == HdrTag.HDR || formats.contains(wanted._format)
                        // HDR10+ is HDR10 with more metadata: a player without HDR10+ shows it as HDR10
                        || (wanted == HdrTag.HDR10 && formats.contains(Hdr.HDR10_PLUS))) {
                    return Outcome.PASS;
                }
                return formats.equals(Set.of(Hdr.OTHER)) ? Outcome.unknown("HDR format is " + text)
                        : Outcome.fail(tag + ", but the HDR format is " + text);
            }
            String transfer = video.getOrDefault("Transfer characteristics", "").trim();
            boolean hlg = transfer.equals("HLG");
            if ((wanted == HdrTag.HDR && (hlg || transfer.equals("PQ"))) || (wanted == HdrTag.HLG && hlg)) {
                return Outcome.PASS;
            }
            if (wanted != HdrTag.DOLBYVISION && transfer.equals("BT.709")) {
                return Outcome.fail(tag + ", but the video has no HDR (" + transfer + ")");
            }
            return missing("HDR format");
        }
    }

    /**
     * media.audio
     *
     * @param multi     tags (as {@link TagMap#key}) that mean at least two audio streams in different languages
     * @param languages tags that mean an audio stream in this language, as ISO 639-1 code
     */
    record Audio(TagMap<Boolean> multi, TagMap<String> languages) implements MediaCheck {
        @Override
        public Outcome check(ParsedName name, MediaFile media) {
            if (!name.anchorFound()) {
                return noAnchor();
            }
            Map<String, Boolean> multiTags = multi.in(name);
            Map<String, String> languageTags = languages.in(name);
            if (multiTags.isEmpty() && languageTags.isEmpty()) {
                return Outcome.PASS;
            }
            if (media.audios() == null || media.audios().isEmpty()) {
                return Outcome.unknown("no audio stream");
            }
            Set<String> found = new TreeSet<>();
            boolean allKnown = true;
            for (Map<String, String> audio : media.audios()) {
                String language = AudioLanguageRule.canonical(audio.get("Language"));
                if (language == null) {
                    allKnown = false;
                } else {
                    found.add(language);
                }
            }
            String streams = String.join(", ", found);
            List<String> missing = new ArrayList<>();
            if (!multiTags.isEmpty() && found.size() < 2) {
                String tag = multiTags.keySet().iterator().next();
                if (media.audios().size() < 2) {
                    return Outcome.fail(tag + ", but there is one audio stream");
                }
                if (allKnown) {
                    return Outcome.fail(tag + ", but every audio stream is " + streams);
                }
                missing.add(tag);
            }
            for (Map.Entry<String, String> tag : languageTags.entrySet()) {
                if (!found.contains(tag.getValue())) {
                    if (allKnown) {
                        return Outcome.fail(tag.getKey() + ", but the audio is " + streams);
                    }
                    missing.add(tag.getKey());
                }
            }
            return missing.isEmpty() ? Outcome.PASS
                    : Outcome.unknown(String.join(", ", missing) + ": an audio stream has no known language");
        }
    }

    /** media.framerate: one of these frame rates */
    record FrameRate(String text, List<Double> allowed) implements MediaCheck {
        /** mediainfo prints three decimals */
        private static final double TOLERANCE = 0.0051;

        @Override
        public Outcome check(ParsedName name, MediaFile media) {
            Map<String, String> video = video(media);
            if (video == null) {
                return noVideo();
            }
            if ("Variable".equalsIgnoreCase(video.getOrDefault("Frame rate mode", "").trim())) {
                return Outcome.unknown("variable frame rate");
            }
            OptionalDouble rate = MediaInfoValues.frameRate(video.get("Frame rate"));
            if (rate.isEmpty()) {
                return missing("Frame rate");
            }
            return allowed.stream().anyMatch(a -> Math.abs(a - rate.getAsDouble()) < TOLERANCE) ? Outcome.PASS
                    : Outcome.fail(rate.getAsDouble() + " fps, allowed: " + text);
        }
    }

    /** media.bitrate: at least this video bit rate, in kb/s */
    record BitRate(int min) implements MediaCheck {
        @Override
        public Outcome check(ParsedName name, MediaFile media) {
            Map<String, String> video = video(media);
            if (video == null) {
                return noVideo();
            }
            OptionalLong rate = MediaInfoValues.bitRate(video.get("Bit rate"));
            if (rate.isEmpty()) {
                return missing("Bit rate");
            }
            return rate.getAsLong() >= min * 1000L ? Outcome.PASS
                    : Outcome.fail("video of " + rate.getAsLong() / 1000 + " kb/s, at least " + min + " expected");
        }
    }

    /** media.container: one of these container formats, as mediainfo names them */
    record Container(List<String> allowed) implements MediaCheck {
        @Override
        public Outcome check(ParsedName name, MediaFile media) {
            String format = media.general() == null ? null : media.general().get("Format");
            if (format == null || format.isBlank()) {
                return missing("Format");
            }
            return allowed.stream().anyMatch(format.trim()::equalsIgnoreCase) ? Outcome.PASS
                    : Outcome.fail(format + ", allowed: " + String.join(", ", allowed));
        }
    }
}
