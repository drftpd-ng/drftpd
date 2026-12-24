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
package org.drftpd.mediainfo.master;

import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.dynamicdata.KeyNotFoundException;
import org.drftpd.master.slavemanagement.RemoteSlave;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.mediainfo.common.MediaInfo;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the master does with a slave that sends no media info because MediaInfo is missing there. */
public class MediaInfoVFSDataTest {

    private static class FakeFile extends FileHandle {
        final List<MediaInfo> stored = new ArrayList<>();

        FakeFile() {
            super("/TV/Some.Release/sample.mkv");
        }

        @Override
        public boolean exists() {
            return true;
        }

        @Override
        public boolean isUploading() {
            return false;
        }

        @Override
        public long getSize() {
            return 1000L;
        }

        @Override
        public long getXfertime() {
            return 10L;
        }

        @Override
        public long getCheckSum() {
            return 0xCAFEL;
        }

        @Override
        public RemoteSlave getASlaveForFunction() {
            return new RemoteSlave("slave1");
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getPluginMetaData(Key<T> key) throws KeyNotFoundException {
            if (stored.isEmpty()) {
                throw new KeyNotFoundException();
            }
            return (T) stored.getLast();
        }

        @Override
        public <T> T removePluginMetaData(Key<T> key) {
            stored.clear();
            return null;
        }

        @Override
        public <T> void addPluginMetaData(Key<T> key, T object) {
            stored.add((MediaInfo) object);
        }
    }

    @Test
    public void nothingIsStoredAndTheSlaveIsAskedAgain() throws Exception {
        FakeFile file = new FakeFile();
        List<MediaInfo> replies = new ArrayList<>();
        MediaInfo real = new MediaInfo();
        replies.add(null);
        replies.add(null);
        replies.add(real); // MediaInfo was installed
        MediaInfoVFSData data = new MediaInfoVFSData(file) {
            @Override
            MediaInfo requestMediaInfo(RemoteSlave rslave) {
                return replies.removeFirst();
            }
        };

        for (int i = 0; i < 2; i++) {
            assertThrows(NoMediaInfoFromSlaveException.class, data::getMediaInfo);
            assertEquals(List.of(), file.stored);
        }
        assertSame(real, data.getMediaInfo());
        assertSame(real, data.getMediaInfo(), "now from the metadata of the file");
        assertTrue(replies.isEmpty());
    }

    @Test
    public void oneWarningPerSlaveAndHour() {
        long now = 1_000_000_000L;
        assertTrue(MediaInfoVFSData.warnAgain("warn1", now));
        assertFalse(MediaInfoVFSData.warnAgain("warn1", now));
        assertFalse(MediaInfoVFSData.warnAgain("warn1", now + MediaInfoVFSData.WARN_INTERVAL_MILLIS - 1));
        assertTrue(MediaInfoVFSData.warnAgain("warn2", now), "each slave on its own");
        assertTrue(MediaInfoVFSData.warnAgain("warn1", now + MediaInfoVFSData.WARN_INTERVAL_MILLIS));
    }
}
