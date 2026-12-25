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

import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.exceptions.SlaveResponseTimeoutException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.exceptions.UnsupportedSlaveCommandException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;

/**
 * Asks the slaves holding a file one after the other until one answers.
 * <ul>
 * <li>Slave offline or timed out: try the next one; if none answered, {@link SlaveOfflineException} (retry later).</li>
 * <li>Slave does not have the file: try the next one; if every slave lacks it, a plain {@link IOException}.</li>
 * <li>Slave too old for the command: try the next one; if none answered and none is offline,
 * {@link UnsupportedSlaveCommandException} (not retried).</li>
 * <li>Any other slave error (corrupt or crafted archive, size limit): a plain {@link IOException} at once, so the
 * build fails and is not retried.</li>
 * </ul>
 */
final class SlaveAttempts {

    interface Attempt<S> {
        AsyncResponse run(S slave) throws SlaveUnavailableException, RemoteIOException;
    }

    private SlaveAttempts() {
    }

    static <S> AsyncResponse firstAnswer(String path, Collection<S> slaves, Function<S, String> nameOf,
                                         Attempt<S> attempt) throws IOException {
        boolean unreachable = false;
        IOException missing = null;
        List<String> outdated = new ArrayList<>();
        for (S slave : slaves) {
            try {
                return attempt.run(slave);
            } catch (SlaveUnavailableException e) {
                unreachable = true;
            } catch (RemoteIOException e) {
                IOException cause = e.getCause();
                if (cause instanceof SlaveResponseTimeoutException) {
                    unreachable = true;
                } else if (cause instanceof FileNotFoundException) {
                    missing = cause;
                } else if (cause instanceof UnsupportedSlaveCommandException) {
                    outdated.add(nameOf.apply(slave));
                } else {
                    String message = cause == null ? String.valueOf(e.getMessage()) : cause.getMessage();
                    throw new IOException(nameOf.apply(slave) + ": " + message, cause);
                }
            }
        }
        if (!unreachable && !outdated.isEmpty()) {
            throw new UnsupportedSlaveCommandException("slave " + String.join(", ", outdated)
                    + " runs an older version that cannot do this, update it");
        }
        if (unreachable || missing == null) {
            throw new SlaveOfflineException("no online slave answered for " + path);
        }
        throw new IOException(path + " is missing on its slaves: " + missing.getMessage());
    }
}
