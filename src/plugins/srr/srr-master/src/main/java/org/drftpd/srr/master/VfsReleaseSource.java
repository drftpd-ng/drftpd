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

import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.common.exceptions.RemoteIOException;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.nuke.metadata.NukeData;
import org.drftpd.master.exceptions.NoAvailableSlaveException;
import org.drftpd.master.exceptions.SlaveUnavailableException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.ObjectNotValidException;
import org.drftpd.srr.common.AsyncResponseRarHeaders;
import org.drftpd.srr.common.AsyncResponseStoredFile;
import org.drftpd.srr.common.RarVolumeHeaders;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link ReleaseSource} backed by the VFS and the slaves holding the files.
 */
public class VfsReleaseSource implements ReleaseSource {

    private interface Request {
        String issue(SrrIssuer issuer, RemoteSlave rslave, String path) throws SlaveUnavailableException;
    }

    private final DirectoryHandle _dir;

    public VfsReleaseSource(DirectoryHandle dir) {
        _dir = dir;
    }

    @Override
    public String getPath() {
        return _dir.getPath();
    }

    @Override
    public boolean isNuked() {
        try {
            _dir.getPluginMetaData(NukeData.NUKEDATA);
            return true;
        } catch (KeyNotFoundException | FileNotFoundException e) {
            return false;
        }
    }

    @Override
    public Map<String, Long> getFiles() throws IOException {
        Map<String, Long> files = new LinkedHashMap<>();
        for (FileHandle file : _dir.getFilesUnchecked()) {
            files.put(file.getName(), file.getSize());
        }
        return files;
    }

    @Override
    public byte[] fetchStoredFile(String name, int maxBytes) throws IOException {
        AsyncResponse r = fetch(name, (issuer, rslave, path) -> issuer.issueStoredFile(rslave, path, maxBytes));
        return ((AsyncResponseStoredFile) r).getData();
    }

    @Override
    public RarVolumeHeaders fetchRarHeaders(String name) throws IOException {
        AsyncResponse r = fetch(name, SrrIssuer::issueRarHeaders);
        return ((AsyncResponseRarHeaders) r).getHeaders();
    }

    /** Asks each online slave holding the file in turn; offline slaves and slaves missing the file are skipped. */
    private AsyncResponse fetch(String name, Request request) throws IOException {
        FileHandle file;
        try {
            file = _dir.getFileUnchecked(name);
        } catch (ObjectNotValidException e) {
            throw new IOException(name + " is not a file");
        }
        Collection<RemoteSlave> slaves;
        try {
            slaves = file.getAvailableSlaves();
        } catch (NoAvailableSlaveException e) {
            throw new SlaveOfflineException("no online slave holds " + file.getPath());
        }
        IOException lastMissing = null;
        for (RemoteSlave rslave : slaves) {
            try {
                long generation = rslave.getConnectionGeneration();
                String index = request.issue(getIssuer(), rslave, file.getPath());
                return rslave.fetchResponse(index, rslave.getResponseTimeout(), generation);
            } catch (SlaveUnavailableException e) {
                // went offline while asking, try the next one
            } catch (RemoteIOException e) {
                IOException cause = e.getCause();
                if (cause instanceof FileNotFoundException) {
                    lastMissing = cause;
                    continue;
                }
                throw new IOException(rslave.getName() + ": " + cause.getMessage(), cause);
            }
        }
        if (lastMissing != null) {
            throw new IOException(file.getPath() + " is missing on its slaves: " + lastMissing.getMessage());
        }
        throw new SlaveOfflineException("no online slave answered for " + file.getPath());
    }

    private static SrrIssuer getIssuer() {
        return (SrrIssuer) GlobalContext.getGlobalContext().getSlaveManager().getProtocolCentral()
                .getIssuerForClass(SrrIssuer.class);
    }
}
