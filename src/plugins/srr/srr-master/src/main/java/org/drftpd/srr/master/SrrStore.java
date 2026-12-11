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

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;

/**
 * Where SRR files are kept on the master, outside the VFS: {@code <srr.dir>/<section>/<release path>.srr}, the
 * release path being relative to the section base directory.
 */
public final class SrrStore {

    private SrrStore() {
    }

    /**
     * @param srrDir       srr.dir from the configuration
     * @param sectionName  section of the release ("default" is used when empty)
     * @param relativePath release path relative to the section base directory, "/" separated
     * @return the SRR file; every segment is mapped with {@link #encodeSegment(String)}
     */
    public static Path target(Path srrDir, String sectionName, String relativePath) {
        String section = sectionName == null || sectionName.isBlank() ? "default" : sectionName;
        String rel = relativePath.startsWith("/") ? relativePath.substring(1) : relativePath;
        if (rel.isEmpty()) {
            throw new IllegalArgumentException("not a release directory: the section base directory itself");
        }
        Path p = srrDir.resolve(encodeSegment(section));
        String[] segments = rel.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            String encoded = encodeSegment(segments[i]);
            p = p.resolve(i == segments.length - 1 ? encoded + ".srr" : encoded);
        }
        Path base = srrDir.toAbsolutePath().normalize();
        if (!p.toAbsolutePath().normalize().startsWith(base)) {
            throw new IllegalArgumentException("refused SRR path outside srr.dir: " + relativePath);
        }
        return p;
    }

    /** Device names Windows reserves, alone or followed by an extension ("NUL", "con.txt", "Con.Air.1997"). */
    private static final Pattern RESERVED = Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[0-9\u00b9\u00b2\u00b3]"
            + "|LPT[0-9\u00b9\u00b2\u00b3])(\\..*)?");

    /**
     * Maps a VFS name to a file name that is valid on Windows and Unix, the same way on every OS, so a store copied
     * between systems stays valid. Percent-encoding, reversed by {@link #decodeSegment(String)}:
     * <ul>
     * <li>'%' becomes "%25", so the mapping is one to one: two names never give the same file name;</li>
     * <li>control characters and {@code < > : " / \ | ? *} become %XX;</li>
     * <li>a Windows reserved device name (CON, PRN, AUX, NUL, COM0-9, LPT0-9, with any extension, any case) gets
     * its first letter encoded: "Con.Air.1997" becomes "%43on.Air.1997";</li>
     * <li>a trailing dot or space is encoded: "name." becomes "name%2E".</li>
     * </ul>
     * Empty, "." and ".." are refused: they are not release names.
     */
    public static String encodeSegment(String segment) {
        if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
            throw new IllegalArgumentException("refused path segment: \"" + segment + "\"");
        }
        StringBuilder sb = new StringBuilder(segment.length() + 8);
        boolean reserved = RESERVED.matcher(segment).matches();
        int last = segment.length() - 1;
        for (int i = 0; i <= last; i++) {
            char c = segment.charAt(i);
            boolean escape = c == '%' || c < 0x20 || c == 0x7f || "<>:\"/\\|?*".indexOf(c) >= 0
                    || (i == 0 && reserved) || (i == last && (c == '.' || c == ' '));
            if (escape) {
                sb.append('%').append(String.format("%02X", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Reverse of {@link #encodeSegment(String)}. */
    public static String decodeSegment(String encoded) {
        StringBuilder sb = new StringBuilder(encoded.length());
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            if (c == '%') {
                if (i + 2 >= encoded.length()) {
                    throw new IllegalArgumentException("bad escape in " + encoded);
                }
                sb.append((char) Integer.parseInt(encoded.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Writes the file through a temporary file in the same directory, replacing an older SRR. */
    public static void write(Path target, byte[] srr) throws IOException {
        try {
            Files.createDirectories(target.getParent());
        } catch (FileAlreadyExistsException e) {
            throw new IOException(e.getFile() + " exists and is not a directory", e);
        }
        if (Files.isDirectory(target)) {
            throw new IOException(target + " exists and is a directory");
        }
        Path tmp = Files.createTempFile(target.getParent(), ".srr-", ".tmp");
        try {
            Files.write(tmp, srr);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
