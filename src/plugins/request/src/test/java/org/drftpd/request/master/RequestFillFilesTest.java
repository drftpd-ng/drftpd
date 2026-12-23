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
package org.drftpd.request.master;

import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class RequestFillFilesTest {

    private static FileHandle file(String name, String owner, long size, boolean uploading, boolean vanished) {
        return new FileHandle("/REQUESTS/x/" + name) {
            @Override
            public String getUsername() throws FileNotFoundException {
                if (vanished) {
                    throw new FileNotFoundException(name);
                }
                return owner;
            }

            @Override
            public long getSize() throws FileNotFoundException {
                if (vanished) {
                    throw new FileNotFoundException(name);
                }
                return size;
            }

            @Override
            public boolean isUploading() throws FileNotFoundException {
                if (vanished) {
                    throw new FileNotFoundException(name);
                }
                return uploading;
            }
        };
    }

    @Test
    public void filesStillUploadingDoNotCount() {
        long big = RequestSettings.DEFAULT_FILL_MIN_SIZE * 10;
        List<Map.Entry<String, Long>> files = Request.countedFiles(List.of(
                file("a.rar", "alice", 1L, false, false),
                file("b.rar", "alice", big, true, false),
                file("c.rar", "bob", 5L, false, true)));
        assertEquals(List.of(Map.entry("alice", 1L)), files);
        assertEquals(Request.FillCheck.TOO_SMALL,
                Request.checkFill("alice", false, files, RequestSettings.DEFAULT_FILL_MIN_SIZE));
    }

    @Test
    public void finishedFilesCount() {
        long big = RequestSettings.DEFAULT_FILL_MIN_SIZE * 10;
        List<Map.Entry<String, Long>> files = Request.countedFiles(List.of(file("b.rar", "alice", big, false, false)));
        assertEquals(Request.FillCheck.ALLOWED,
                Request.checkFill("alice", false, files, RequestSettings.DEFAULT_FILL_MIN_SIZE));
    }
}
