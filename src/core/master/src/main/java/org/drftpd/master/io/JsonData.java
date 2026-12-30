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
package org.drftpd.master.io;

import com.cedarsoftware.util.io.JsonIoException;
import com.cedarsoftware.util.io.JsonWriter;
import org.drftpd.common.dynamicdata.KeyedMap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Writes the data the master stores as json: users, groups, slaves, the nuke log and the VFS.
 */
public final class JsonData {

    private JsonData() {
    }

    /**
     * Writes the object graph to {@code out}. The json is made first: if that fails, for example because a list
     * changes meanwhile, nothing is written, so a {@link SafeFileOutputStream} keeps the previous file.
     *
     * @param data the maps of the object that other threads can change. They are locked while the json is made, not
     *             while it is written to {@code out}: a key added meanwhile would stop the write
     * @throws JsonIoException if the object cannot be written as json
     */
    public static void write(OutputStream out, Object object, KeyedMap<?, ?>... data) throws IOException {
        ByteArrayOutputStream json = new ByteArrayOutputStream(4096);
        toJson(json, object, data, 0);
        json.writeTo(out);
    }

    private static void toJson(ByteArrayOutputStream json, Object object, KeyedMap<?, ?>[] data, int locked)
            throws IOException {
        if (locked < data.length) {
            KeyedMap<?, ?> map = data[locked];
            // a file can have null for a map
            synchronized (map != null ? map : json) {
                toJson(json, object, data, locked + 1);
            }
            return;
        }
        Map<String, Object> params = new HashMap<>();
        params.put(JsonWriter.PRETTY_PRINT, true);
        try (JsonWriter writer = new JsonWriter(json, params)) {
            writer.write(object);
        }
    }
}
