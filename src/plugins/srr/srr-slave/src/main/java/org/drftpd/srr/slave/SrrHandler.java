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
package org.drftpd.srr.slave;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.exceptions.AsyncResponseException;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.slave.protocol.AbstractHandler;
import org.drftpd.slave.protocol.SlaveProtocolCentral;
import org.drftpd.slave.vfs.Root;
import org.drftpd.srr.common.AsyncResponseRarHeaders;
import org.drftpd.srr.common.AsyncResponseSample;
import org.drftpd.srr.common.AsyncResponseStoredFile;
import org.drftpd.srr.common.RarBlockWalker;
import org.drftpd.srr.common.RarVolumeHeaders;
import org.drftpd.srr.common.SampleResult;
import org.drftpd.srr.common.SrrProtocol;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;

/**
 * Slave side of the SRR plugin: reads RAR header blocks, small files and the structure of samples for the master.
 * Read-only, never returns packed RAR data or video data.
 */
public class SrrHandler extends AbstractHandler {
    private static final Logger logger = LogManager.getLogger(SrrHandler.class);

    /** One sample at a time on this slave. */
    private final Semaphore _sampleLock = new Semaphore(1);

    public SrrHandler(SlaveProtocolCentral central) {
        super(central);
    }

    @Override
    public String getProtocolName() {
        return SrrProtocol.PROTOCOL_NAME;
    }

    /** Args: VFS path of the volume. */
    public AsyncResponse handleSrrRarHeaders(AsyncCommandArgument ac) {
        try {
            return new AsyncResponseRarHeaders(ac.getIndex(), readRarHeaders(roots(), ac.getArgs()));
        } catch (IOException e) {
            logger.debug("SRR headers of {} failed: {}", ac.getArgs(), e.getMessage());
            return new AsyncResponseException(ac.getIndex(), e);
        } catch (RuntimeException e) {
            return unexpected(ac, e);
        }
    }

    /** Args: VFS path, maximum size in bytes. */
    public AsyncResponse handleSrrStoredFile(AsyncCommandArgument ac) {
        String[] args = ac.getArgsArray();
        try {
            if (args.length != 2) {
                throw new IOException("Expected a path and a maximum size");
            }
            int maxBytes;
            try {
                maxBytes = Integer.parseInt(args[1]);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid maximum size: " + args[1]);
            }
            return new AsyncResponseStoredFile(ac.getIndex(), readStoredFile(roots(), args[0], maxBytes));
        } catch (IOException e) {
            logger.debug("SRR stored file {} failed: {}", args.length > 0 ? args[0] : "", e.getMessage());
            return new AsyncResponseException(ac.getIndex(), e);
        } catch (RuntimeException e) {
            return unexpected(ac, e);
        }
    }

    /**
     * Args: VFS path of the sample, maximum size in bytes. Runs in the thread of this command, so transfers and other
     * commands go on; one sample at a time, read at a limited rate.
     */
    public AsyncResponse handleSrrSample(AsyncCommandArgument ac) {
        String[] args = ac.getArgsArray();
        try {
            if (args.length != 2) {
                throw new IOException("Expected a path and a maximum size");
            }
            long maxBytes;
            try {
                maxBytes = Long.parseLong(args[1]);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid maximum size: " + args[1]);
            }
            return new AsyncResponseSample(ac.getIndex(), readSample(roots(), args[0], maxBytes, _sampleLock));
        } catch (IOException e) {
            logger.debug("SRR sample {} failed: {}", args.length > 0 ? args[0] : "", e.getMessage());
            return new AsyncResponseException(ac.getIndex(), e);
        } catch (RuntimeException e) {
            return unexpected(ac, e);
        }
    }

    /**
     * A bug or a crafted file must only fail this build: an unchecked exception reaching SlaveProtocolCentral would
     * make the master set the slave offline.
     */
    private static AsyncResponse unexpected(AsyncCommandArgument ac, RuntimeException e) {
        logger.warn("SRR: {} on {} failed", ac.getName(), String.join(",", ac.getArgsArray()), e);
        return new AsyncResponseException(ac.getIndex(),
                new IOException("SRR " + ac.getName() + " failed: " + e.getClass().getSimpleName()));
    }

    static RarVolumeHeaders readRarHeaders(List<Path> roots, String vfsPath) throws IOException {
        Path file = SlavePathResolver.resolve(roots, vfsPath);
        try (SeekableByteChannel ch = Files.newByteChannel(file, StandardOpenOption.READ)) {
            return RarBlockWalker.walk(ch, file.getFileName().toString());
        }
    }

    static byte[] readStoredFile(List<Path> roots, String vfsPath, int maxBytes) throws IOException {
        if (maxBytes <= 0) {
            throw new IOException("Invalid maximum size: " + maxBytes);
        }
        int cap = Math.min(maxBytes, SrrProtocol.MAX_STORED_FILE_BYTES);
        Path file = SlavePathResolver.resolve(roots, vfsPath);
        try (SeekableByteChannel ch = Files.newByteChannel(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size > cap) {
                throw new IOException(vfsPath + " is " + size + " bytes, above the limit of " + cap);
            }
            ByteBuffer buf = ByteBuffer.allocate((int) size);
            while (buf.hasRemaining()) {
                if (ch.read(buf) < 0) {
                    break;
                }
            }
            if (buf.hasRemaining()) {
                throw new IOException(vfsPath + " shrank while reading");
            }
            return buf.array();
        }
    }

    /** A sample we cannot use is an answer, not an error: only a missing or unreadable file throws. */
    static SampleResult readSample(List<Path> roots, String vfsPath, long maxBytes, Semaphore lock)
            throws IOException {
        Path file = SlavePathResolver.resolve(roots, vfsPath);
        if (!lock.tryAcquire()) {
            return SampleResult.busy("the slave is reading another sample");
        }
        try {
            return SampleResult.ok(SrsBuilder.build(new SampleFile(file), file.getFileName().toString(), maxBytes));
        } catch (SampleChangedException e) {
            return SampleResult.busy(e.getMessage());
        } catch (SampleException e) {
            return SampleResult.noData(e.getMessage());
        } finally {
            lock.release();
        }
    }

    private List<Path> roots() {
        List<Path> roots = new ArrayList<>();
        for (Root root : getSlaveObject().getRoots().getRootList()) {
            roots.add(Path.of(root.getPath()));
        }
        return roots;
    }
}
