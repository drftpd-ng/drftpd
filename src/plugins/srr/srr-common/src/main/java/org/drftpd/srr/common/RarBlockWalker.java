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
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Walks the blocks of a RAR 1.5 - 4.x volume and keeps what an SRR file stores for it.
 * <p>
 * Written from the RAR technical notes 3.00 and 4.00 (block header HEAD_CRC, HEAD_TYPE, HEAD_FLAGS, HEAD_SIZE, the
 * optional ADD_SIZE when HEAD_FLAGS has 0x8000, the file header with PACK_SIZE and HIGH_PACK_SIZE) and from the SRR
 * file format description 0.2 (sections IX to XI: which blocks keep their data in an SRR, the SRR RAR padding block).
 * <ul>
 * <li>File headers (0x74), old style subblocks (0x77) and old style recovery records (0x78): header only, the data
 * that follows is skipped with a seek.</li>
 * <li>Subblocks (0x7a): the recovery record subblock ("RR") is kept without its data, the others (comment "CMT",
 * authenticity "AV", ...) are kept whole.</li>
 * <li>Other blocks: HEAD_SIZE bytes, plus ADD_SIZE bytes when HEAD_FLAGS has 0x8000.</li>
 * <li>Bytes after the end of archive block (0x7b) are kept in an SRR padding block.</li>
 * </ul>
 * Only the header bytes are read: the volume is never read whole. Every length read from the file is checked against
 * the file size and against {@link SrrProtocol} limits before anything is allocated.
 */
public final class RarBlockWalker {

    static final byte[] RAR4_MARKER = {0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00};
    /** RAR 5.0 signature, from the RAR 5.0 technical note. */
    static final byte[] RAR5_MARKER = {0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00};

    static final int TYPE_MARKER = 0x72;
    static final int TYPE_MAIN = 0x73;
    static final int TYPE_FILE = 0x74;
    static final int TYPE_OLD_SUB = 0x77;
    static final int TYPE_OLD_RECOVERY = 0x78;
    static final int TYPE_SUB = 0x7a;
    static final int TYPE_END = 0x7b;

    static final int FLAG_LONG_BLOCK = 0x8000;
    static final int FLAG_LARGE = 0x0100;
    static final int MAIN_FLAG_ENCRYPTED_HEADERS = 0x0080;

    private static final int BASE_HEAD = 7;
    /** Size of a file header up to and including ATTR, without HIGH_PACK_SIZE/HIGH_UNP_SIZE and name. */
    private static final int FILE_HEAD_FIXED = 32;

    private RarBlockWalker() {
    }

    /**
     * @param channel the volume, positioned anywhere (it is read with absolute positions)
     * @param name    volume file name, copied into the result
     * @return the SRR bytes of the volume, or a RAR5 / NOT_RAR status
     * @throws RarFormatException on a truncated or corrupt volume, encrypted headers, or a size limit
     */
    public static RarVolumeHeaders walk(SeekableByteChannel channel, String name) throws IOException {
        long size = channel.size();
        byte[] signature = readAt(channel, 0, (int) Math.min(size, RAR5_MARKER.length));
        if (startsWith(signature, RAR5_MARKER)) {
            return RarVolumeHeaders.unsupported(RarVolumeHeaders.Status.RAR5, name, size);
        }
        if (!startsWith(signature, RAR4_MARKER)) {
            return RarVolumeHeaders.unsupported(RarVolumeHeaders.Status.NOT_RAR, name, size);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean recoveryRemoved = false;
        boolean endSeen = false;
        int blocks = 0;
        long pos = 0;

        while (pos < size) {
            if (endSeen) {
                long padding = size - pos;
                if (padding > SrrProtocol.MAX_PADDING_BYTES) {
                    throw new RarFormatException(name + ": " + padding + " bytes after the end of archive block");
                }
                byte[] data = readAt(channel, pos, (int) padding);
                checkRoom(out, (long) SrrWriter.PADDING_HEAD_SIZE + data.length, name);
                SrrWriter.writePaddingBlock(out, data);
                break;
            }
            if (++blocks > SrrProtocol.MAX_BLOCKS_PER_VOLUME) {
                throw new RarFormatException(name + ": more than " + SrrProtocol.MAX_BLOCKS_PER_VOLUME + " blocks");
            }
            if (size - pos < BASE_HEAD) {
                throw new RarFormatException(name + ": truncated block header at offset " + pos);
            }
            byte[] base = readAt(channel, pos, BASE_HEAD);
            int type = base[2] & 0xff;
            int flags = u16(base, 3);
            int headSize = u16(base, 5);

            if (pos == 0 && type != TYPE_MARKER) {
                throw new RarFormatException(name + ": no marker block");
            }
            if (type < TYPE_MARKER || type > TYPE_END) {
                throw new RarFormatException(name + ": unknown block type 0x" + Integer.toHexString(type)
                        + " at offset " + pos);
            }
            if (type == TYPE_MARKER) {
                if (pos != 0) {
                    throw new RarFormatException(name + ": marker block at offset " + pos);
                }
                // The marker is a fixed byte sequence; its "flags" 0x1a21 have no meaning
                out.write(base, 0, BASE_HEAD);
                pos += BASE_HEAD;
                continue;
            }
            if (headSize < BASE_HEAD) {
                throw new RarFormatException(name + ": block header size " + headSize + " at offset " + pos);
            }
            if (headSize > size - pos) {
                throw new RarFormatException(name + ": truncated block at offset " + pos);
            }
            byte[] header = readAt(channel, pos, headSize);

            if (type == TYPE_MAIN && (flags & MAIN_FLAG_ENCRYPTED_HEADERS) != 0) {
                throw new RarFormatException(name + ": encrypted headers are not supported");
            }

            long addSize = 0;
            if ((flags & FLAG_LONG_BLOCK) != 0) {
                if (headSize < BASE_HEAD + 4) {
                    throw new RarFormatException(name + ": block at offset " + pos + " too short for ADD_SIZE");
                }
                addSize = u32(header, 7);
            }
            boolean fileLike = type == TYPE_FILE || type == TYPE_SUB;
            if (fileLike) {
                int fixed = FILE_HEAD_FIXED + ((flags & FLAG_LARGE) != 0 ? 8 : 0);
                if (headSize < fixed) {
                    throw new RarFormatException(name + ": file header at offset " + pos + " too short");
                }
                if ((flags & FLAG_LARGE) != 0) {
                    addSize |= u32(header, 32) << 32;
                }
            }

            boolean keepData;
            if (type == TYPE_FILE || type == TYPE_OLD_SUB || type == TYPE_OLD_RECOVERY) {
                keepData = false;
                if (type == TYPE_OLD_RECOVERY && addSize > 0) {
                    recoveryRemoved = true;
                }
            } else if (type == TYPE_SUB) {
                keepData = !isRecoverySubBlock(header, flags, name, pos);
                if (!keepData && addSize > 0) {
                    recoveryRemoved = true;
                }
            } else {
                keepData = true;
            }

            // pos + headSize <= size here; no addition that could overflow with a crafted 64 bit ADD_SIZE
            if (addSize < 0 || addSize > size - pos - headSize) {
                throw new RarFormatException(name + ": block data at offset " + pos + " runs past the end of the file");
            }
            // headSize + addSize <= size - pos after the check above: no overflow
            checkRoom(out, keepData ? headSize + addSize : headSize, name);
            out.write(header, 0, headSize);
            if (keepData && addSize > 0) {
                out.write(readAt(channel, pos + headSize, (int) addSize));
            }
            pos = Math.addExact(pos, Math.addExact(headSize, addSize));
            if (type == TYPE_END) {
                endSeen = true;
            }
        }
        return new RarVolumeHeaders(RarVolumeHeaders.Status.OK, name, size, out.toByteArray(), recoveryRemoved);
    }

    /** A subblock (0x7a) uses the file header layout: NAME_SIZE at offset 26, the name after ATTR (and HIGH_*). */
    private static boolean isRecoverySubBlock(byte[] header, int flags, String name, long pos)
            throws RarFormatException {
        int nameSize = u16(header, 26);
        int nameOffset = FILE_HEAD_FIXED + ((flags & FLAG_LARGE) != 0 ? 8 : 0);
        if (nameOffset + nameSize > header.length) {
            throw new RarFormatException(name + ": subblock name at offset " + pos + " runs past its header");
        }
        String subName = new String(header, nameOffset, nameSize, StandardCharsets.ISO_8859_1);
        return subName.equals("RR");
    }

    private static void checkRoom(ByteArrayOutputStream out, long more, String name) throws RarFormatException {
        if (more < 0 || more > SrrProtocol.MAX_VOLUME_SRR_BYTES - out.size()) {
            throw new RarFormatException(name + ": SRR data for this volume above "
                    + SrrProtocol.MAX_VOLUME_SRR_BYTES + " bytes");
        }
    }

    private static byte[] readAt(SeekableByteChannel channel, long pos, int length) throws IOException {
        if (pos < 0 || length < 0) {
            throw new RarFormatException("invalid read at offset " + pos + " of " + length + " bytes");
        }
        ByteBuffer buf = ByteBuffer.allocate(length);
        channel.position(pos);
        while (buf.hasRemaining()) {
            if (channel.read(buf) < 0) {
                throw new RarFormatException("unexpected end of file at offset " + (pos + buf.position()));
            }
        }
        return buf.array();
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        return data.length >= prefix.length && Arrays.equals(data, 0, prefix.length, prefix, 0, prefix.length);
    }

    static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    static long u32(byte[] b, int off) {
        return (u16(b, off) | ((long) u16(b, off + 2) << 16)) & 0xffffffffL;
    }
}
