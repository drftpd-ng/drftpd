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
package org.drftpd.srr.common;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Writes the SRR specific blocks, following the SRR file format description 0.2, section XI. All values are little
 * endian; HEAD_CRC of SRR blocks is the type byte repeated.
 * <pre>
 * SRR Header Block      69 69 69, flags 0x0001 (application name present), HEAD_SIZE, APP_NAME_SIZE, APP_NAME
 * SRR Stored File Block 6A 6A 6A, flags 0x8000, HEAD_SIZE, ADD_SIZE (file size), NAME_SIZE, NAME, file data
 * SRR RAR File Block    71 71 71, flags 0x0001 if recovery data was removed, HEAD_SIZE, NAME_SIZE, NAME
 * SRR RAR Padding Block 6C 6C 6C, flags 0x8000, HEAD_SIZE (11), ADD_SIZE, padding data
 * </pre>
 * Names are UTF-8 with "/" as path separator.
 */
public final class SrrWriter {

    public static final int TYPE_SRR_HEADER = 0x69;
    public static final int TYPE_STORED_FILE = 0x6a;
    public static final int TYPE_RAR_FILE = 0x71;
    public static final int TYPE_PADDING = 0x6c;

    public static final int HEADER_FLAG_APP_NAME = 0x0001;
    public static final int RAR_FILE_FLAG_RECOVERY_REMOVED = 0x0001;
    public static final int FLAG_LONG_BLOCK = 0x8000;

    static final int PADDING_HEAD_SIZE = 11;

    private static final int MAX_HEAD_SIZE = 0xffff;
    /** Upper bound of a whole SRR file built in memory. */
    static final int MAX_SRR_BYTES = 64 * 1024 * 1024;

    private final ByteArrayOutputStream _out = new ByteArrayOutputStream();

    /** Starts an SRR file with its header block. */
    public SrrWriter(String appName) {
        byte[] app = appName.getBytes(StandardCharsets.UTF_8);
        int headSize = 7 + 2 + app.length;
        checkHeadSize(headSize, "application name");
        writeBase(_out, TYPE_SRR_HEADER, HEADER_FLAG_APP_NAME, headSize);
        writeU16(_out, app.length);
        _out.write(app, 0, app.length);
    }

    public SrrWriter storedFile(String name, byte[] data) {
        byte[] n = encodeName(name);
        int headSize = 7 + 4 + 2 + n.length;
        checkHeadSize(headSize, name);
        if (data.length > MAX_SRR_BYTES - _out.size() - headSize) {
            throw new IllegalArgumentException("SRR file above " + MAX_SRR_BYTES + " bytes");
        }
        writeBase(_out, TYPE_STORED_FILE, FLAG_LONG_BLOCK, headSize);
        writeU32(_out, data.length);
        writeU16(_out, n.length);
        _out.write(n, 0, n.length);
        _out.write(data, 0, data.length);
        return this;
    }

    /**
     * @param blocks          the bytes produced by {@link RarBlockWalker} for this volume
     * @param recoveryRemoved {@link RarVolumeHeaders#isRecoveryRemoved()}: sets flag 0x0001 of the block
     */
    public SrrWriter rarVolume(String name, byte[] blocks, boolean recoveryRemoved) {
        byte[] n = encodeName(name);
        int headSize = 7 + 2 + n.length;
        checkHeadSize(headSize, name);
        if (blocks.length > MAX_SRR_BYTES - _out.size() - headSize) {
            throw new IllegalArgumentException("SRR file above " + MAX_SRR_BYTES + " bytes");
        }
        writeBase(_out, TYPE_RAR_FILE, recoveryRemoved ? RAR_FILE_FLAG_RECOVERY_REMOVED : 0, headSize);
        writeU16(_out, n.length);
        _out.write(n, 0, n.length);
        _out.write(blocks, 0, blocks.length);
        return this;
    }

    public byte[] toByteArray() {
        return _out.toByteArray();
    }

    static void writePaddingBlock(ByteArrayOutputStream out, byte[] padding) {
        writeBase(out, TYPE_PADDING, FLAG_LONG_BLOCK, PADDING_HEAD_SIZE);
        writeU32(out, padding.length);
        out.write(padding, 0, padding.length);
    }

    private static byte[] encodeName(String name) {
        return name.replace('\\', '/').getBytes(StandardCharsets.UTF_8);
    }

    private static void checkHeadSize(int headSize, String what) {
        if (headSize > MAX_HEAD_SIZE) {
            throw new IllegalArgumentException("Name too long for an SRR block: " + what);
        }
    }

    private static void writeBase(ByteArrayOutputStream out, int type, int flags, int headSize) {
        out.write(type);
        out.write(type);
        out.write(type);
        writeU16(out, flags);
        writeU16(out, headSize);
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xff);
        out.write((v >>> 8) & 0xff);
    }

    private static void writeU32(ByteArrayOutputStream out, long v) {
        writeU16(out, (int) (v & 0xffff));
        writeU16(out, (int) ((v >>> 16) & 0xffff));
    }
}
