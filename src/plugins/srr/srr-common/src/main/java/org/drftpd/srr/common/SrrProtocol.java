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

/**
 * Names and limits shared by the master and slave parts of the SRR plugin.
 */
public final class SrrProtocol {

    /** Protocol extension name, sent in the master/slave handshake. */
    public static final String PROTOCOL_NAME = "SrrProtocol";

    /** Slave command returning the RAR header blocks of one volume ({@code handleSrrRarHeaders}). */
    public static final String CMD_RAR_HEADERS = "srrRarHeaders";

    /** Slave command returning the content of one small file ({@code handleSrrStoredFile}). */
    public static final String CMD_STORED_FILE = "srrStoredFile";

    /** Upper bound of the SRR data kept for one RAR volume (header blocks, comments, padding). */
    public static final int MAX_VOLUME_SRR_BYTES = 1024 * 1024;

    /** Upper bound of the number of RAR blocks walked in one volume. */
    public static final int MAX_BLOCKS_PER_VOLUME = 100_000;

    /** Upper bound of trailing bytes after the end of archive block (stored as an SRR padding block). */
    public static final int MAX_PADDING_BYTES = 64 * 1024;

    /** Hard cap for a stored file on the slave, whatever the master asks for. */
    public static final int MAX_STORED_FILE_BYTES = 8 * 1024 * 1024;

    private SrrProtocol() {
    }
}
