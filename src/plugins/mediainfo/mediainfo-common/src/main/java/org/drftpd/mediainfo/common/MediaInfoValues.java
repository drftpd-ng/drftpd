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

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the display texts of mediainfo ("1 920 pixels", "23.976 (24000/1001) FPS", "5 000 kb/s") as values.
 * <p>
 * They differ between mediainfo versions. A text that is missing or not understood gives an empty result, never a
 * guess: callers must treat it as unknown.
 */
public final class MediaInfoValues {

    /** What {@code HDR format} says a video stream has */
    public enum Hdr {
        DOLBY_VISION, HDR10, HDR10_PLUS, HLG,
        /** An HDR format, but none of the others */
        OTHER
    }

    /** Thousands are separated by a space, in some builds a no-break space */
    private static final String NUMBER = "(\\d{1,3}(?:[ \\u00a0\\u202f]\\d{3})+|\\d{1,12})(\\.\\d{1,6})?\\s*";

    private static final Pattern PIXELS = Pattern.compile(NUMBER + "pixels?", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHANNELS = Pattern.compile(NUMBER + "channels?", Pattern.CASE_INSENSITIVE);
    private static final Pattern FRAME_RATE = Pattern.compile(NUMBER + "(?:\\(\\d+/\\d+\\)\\s*)?fps",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BIT_RATE = Pattern.compile(NUMBER + "([kmg]?)(?:b/s|bps)", Pattern.CASE_INSENSITIVE);

    private static final Pattern HDR10 = Pattern.compile("HDR10(?!\\+)");

    private MediaInfoValues() {
    }

    /** {@code Width}, {@code Height} */
    public static OptionalInt pixels(String text) {
        return integer(PIXELS, text);
    }

    /** {@code Channel(s)} */
    public static OptionalInt channels(String text) {
        return integer(CHANNELS, text);
    }

    /** {@code Frame rate}, in frames per second */
    public static OptionalDouble frameRate(String text) {
        Matcher m = match(FRAME_RATE, text);
        return m == null ? OptionalDouble.empty() : OptionalDouble.of(number(m).doubleValue());
    }

    /** {@code Bit rate}, in bits per second */
    public static OptionalLong bitRate(String text) {
        Matcher m = match(BIT_RATE, text);
        if (m == null) {
            return OptionalLong.empty();
        }
        int power = switch (m.group(3).toLowerCase(Locale.ROOT)) {
            case "k" -> 3;
            case "m" -> 6;
            case "g" -> 9;
            default -> 0;
        };
        return OptionalLong.of(number(m).movePointRight(power).longValue());
    }

    /**
     * {@code HDR format}
     *
     * @return the formats named in the text; empty when it is missing, which does not mean that there is no HDR: older
     * versions of mediainfo do not have it
     */
    public static Set<Hdr> hdr(String text) {
        Set<Hdr> found = EnumSet.noneOf(Hdr.class);
        if (text == null || text.isBlank()) {
            return found;
        }
        if (text.contains("Dolby Vision")) {
            found.add(Hdr.DOLBY_VISION);
        }
        if (text.contains("HDR10+") || text.contains("SMPTE ST 2094 App 4")) {
            found.add(Hdr.HDR10_PLUS);
        }
        if (HDR10.matcher(text).find()) {
            found.add(Hdr.HDR10);
        }
        if (text.contains("HLG")) {
            found.add(Hdr.HLG);
        }
        if (found.isEmpty()) {
            found.add(Hdr.OTHER);
        }
        return found;
    }

    private static Matcher match(Pattern pattern, String text) {
        Matcher m = text == null ? null : pattern.matcher(text.trim());
        return m != null && m.matches() ? m : null;
    }

    private static BigDecimal number(Matcher m) {
        String fraction = m.group(2) == null ? "" : m.group(2);
        return new BigDecimal(m.group(1).replaceAll("\\D", "") + fraction);
    }

    private static OptionalInt integer(Pattern pattern, String text) {
        Matcher m = match(pattern, text);
        if (m == null || m.group(2) != null) {
            return OptionalInt.empty();
        }
        long value = number(m).longValue();
        return value > Integer.MAX_VALUE ? OptionalInt.empty() : OptionalInt.of((int) value);
    }
}
