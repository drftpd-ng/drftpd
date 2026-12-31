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
package org.drftpd.zipscript.master.sfv;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.TransferState;
import org.drftpd.master.util.FtpRequest;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;

import java.io.FileNotFoundException;
import java.util.Properties;

/**
 * Frees the name of an .sfv whose upload does not get any data ("sfv.stuck.timeout" in zipscript.conf).
 * <p>
 * The file is in the VFS from the STOR on, before the data connection exists. Until that connection fails,
 * nobody else can send the .sfv (it exists) nor another file (sfvfirst.required).
 */
public final class StuckSfvUpload {

    private static final Logger logger = LogManager.getLogger(StuckSfvUpload.class);

    static final String KEY = "sfv.stuck.timeout";

    static final int DEFAULT_SECONDS = 5;

    // how long to wait for the aborted STOR to end, the slave is given one second to answer the abort
    private static final long CLEANUP_WAIT = 3000L;

    private static final Object LOCK = new Object();

    private StuckSfvUpload() {
    }

    /** @return the time in ms an .sfv may stay without data, 0 when this is turned off */
    static long timeout(Properties cfg) {
        String value = cfg.getProperty(KEY, "").trim();
        if (value.isEmpty()) {
            return DEFAULT_SECONDS * 1000L;
        }
        try {
            return Math.max(0, Integer.parseInt(value)) * 1000L;
        } catch (NumberFormatException e) {
            logger.warn("{} in zipscript.conf is not a number: '{}', using {}", KEY, value, DEFAULT_SECONDS);
            return DEFAULT_SECONDS * 1000L;
        }
    }

    /** @return the name in STOR &lt;name&gt; or PRET STOR &lt;name&gt; when it is an .sfv, otherwise null */
    public static String sfvName(String command, String argument) {
        if (argument == null || argument.isBlank()) {
            return null;
        }
        String name = argument;
        if ("PRET".equalsIgnoreCase(command)) {
            FtpRequest pret = new FtpRequest(argument);
            if (!pret.getCommand().equals("STOR") || !pret.hasArgument()) {
                return null;
            }
            name = pret.getArgument();
        }
        return isSfv(name) ? name : null;
    }

    private static boolean isSfv(String name) {
        return name.toLowerCase().endsWith(".sfv");
    }

    /** Frees every .sfv of the directory whose upload is stuck. */
    public static void freeAll(Properties cfg, DirectoryHandle dir, BaseFtpConnection requester) {
        try {
            for (FileHandle file : dir.getFilesUnchecked()) {
                if (isSfv(file.getName())) {
                    free(cfg, file, requester);
                }
            }
        } catch (FileNotFoundException e) {
            // the directory is gone
        }
    }

    /**
     * Aborts the upload of this .sfv when it is stuck, and waits until its STOR has ended. That STOR deletes its
     * empty file by name, so a new file with the same name must not be created before.
     *
     * @param requester the connection that needs the .sfv, its own upload is never aborted
     * @return true if the upload was aborted and the name is free
     */
    public static boolean free(Properties cfg, FileHandle sfv, BaseFtpConnection requester) {
        long timeout = timeout(cfg);
        if (!isStuck(sfv, timeout)) {
            return false;
        }
        // one at a time, and checked again: the .sfv can be a new one from another racer by now
        synchronized (LOCK) {
            BaseFtpConnection uploader = findUploader(sfv, requester);
            if (uploader == null || !isStuck(sfv, timeout)) {
                return false;
            }
            logger.info("The upload of {} by {} got no data for {} seconds, aborting it for {}", sfv.getPath(),
                    uploader.getUsername(), timeout / 1000, requester.getUsername());
            try {
                // like a failed transfer: the STOR of the uploader notices it, answers 426 and deletes the file
                sfv.abortTransfers("No data received for " + timeout / 1000 + " seconds");
            } catch (FileNotFoundException e) {
                // it ended by itself in the meantime
            }
            long end = System.nanoTime() + CLEANUP_WAIT * 1_000_000L;
            while (isUploading(uploader, sfv) && System.nanoTime() < end) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return !isUploading(uploader, sfv) && !sfv.exists();
        }
    }

    private static boolean isStuck(FileHandle sfv, long timeout) {
        try {
            return isStuck(timeout, sfv.isUploading(), sfv.getSize(), System.currentTimeMillis() - sfv.creationTime());
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    static boolean isStuck(long timeout, boolean uploading, long size, long age) {
        return timeout > 0 && uploading && size == 0L && age >= timeout;
    }

    private static BaseFtpConnection findUploader(FileHandle sfv, BaseFtpConnection requester) {
        for (BaseFtpConnection conn : GlobalContext.getConnectionManager().getConnections()) {
            // without the lock first: a transfer that waits for a slave which does not answer holds the lock of its
            // connection, and has nothing to do with this .sfv
            if (conn != requester && isTransferFile(conn.getTransferState(), sfv) && isUploading(conn, sfv)) {
                return conn;
            }
        }
        return null;
    }

    /** From the creation of the file until the STOR has ended, with its cleanup. */
    static boolean isUploading(BaseFtpConnection conn, FileHandle sfv) {
        TransferState state = conn.getTransferState();
        // reset() clears both under this lock
        synchronized (state) {
            return state.getTransferFileCreated() && isTransferFile(state, sfv);
        }
    }

    private static boolean isTransferFile(TransferState state, FileHandle sfv) {
        FileHandle file = state.getTransferFile();
        return file != null && file.getPath().equals(sfv.getPath());
    }
}
