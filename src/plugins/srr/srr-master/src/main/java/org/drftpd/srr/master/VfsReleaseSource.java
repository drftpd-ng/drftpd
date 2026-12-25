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
import org.drftpd.srr.common.AsyncResponseSample;
import org.drftpd.srr.common.AsyncResponseStoredFile;
import org.drftpd.srr.common.RarVolumeHeaders;
import org.drftpd.srr.common.SampleResult;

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

    @Override
    public Map<String, Long> getSampleFiles() throws IOException {
        Map<String, Long> files = new LinkedHashMap<>();
        for (DirectoryHandle dir : _dir.getDirectoriesUnchecked()) {
            if (dir.getName().equalsIgnoreCase("sample")) {
                for (FileHandle file : dir.getFilesUnchecked()) {
                    files.put(dir.getName() + "/" + file.getName(), file.getSize());
                }
            }
        }
        return files;
    }

    @Override
    public SampleResult fetchSample(String path, long maxBytes) throws IOException {
        int slash = path.indexOf('/');
        DirectoryHandle dir;
        try {
            dir = _dir.getDirectoryUnchecked(path.substring(0, slash));
        } catch (ObjectNotValidException e) {
            throw new IOException(path + " is not in a directory");
        }
        return fetchSample(file(dir, path.substring(slash + 1)), getIssuer(), maxBytes);
    }

    static SampleResult fetchSample(FileHandle file, SrrIssuer issuer, long maxBytes) throws IOException {
        if (file.isUploading()) {
            // half a sample would give "no data", which is final
            throw new SlaveOfflineException(file.getPath() + " is still being uploaded");
        }
        AsyncResponse r = fetch(file, issuer, (i, rslave, path) -> i.issueSample(rslave, path, maxBytes));
        return ((AsyncResponseSample) r).getResult();
    }

    private AsyncResponse fetch(String name, Request request) throws IOException {
        return fetch(file(_dir, name), getIssuer(), request);
    }

    private static FileHandle file(DirectoryHandle dir, String name) throws IOException {
        try {
            return dir.getFileUnchecked(name);
        } catch (ObjectNotValidException e) {
            throw new IOException(name + " is not a file");
        }
    }

    /** Asks each online slave holding the file in turn, see {@link SlaveAttempts}. */
    private static AsyncResponse fetch(FileHandle file, SrrIssuer issuer, Request request) throws IOException {
        Collection<RemoteSlave> slaves;
        try {
            slaves = file.getAvailableSlaves();
        } catch (NoAvailableSlaveException e) {
            throw new SlaveOfflineException("no online slave holds " + file.getPath());
        }
        return SlaveAttempts.firstAnswer(file.getPath(), slaves, RemoteSlave::getName, rslave -> {
            long generation = rslave.getConnectionGeneration();
            String index = request.issue(issuer, rslave, file.getPath());
            // a slow reply, or a slave too old for the command, must not set the slave offline
            return rslave.fetchResponseKeepOnline(index, generation);
        });
    }

    private static SrrIssuer getIssuer() {
        return (SrrIssuer) GlobalContext.getGlobalContext().getSlaveManager().getProtocolCentral()
                .getIssuerForClass(SrrIssuer.class);
    }
}
