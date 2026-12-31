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
package org.drftpd.traffic.master;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.io.SafeFileOutputStream;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * What the traffic plugin did to slow and stalled transfers, newest last, kept in a small JSON file.
 * Off unless history.size is set in traffic.conf.
 */
final class KickHistory {

    private static final Logger logger = LogManager.getLogger(KickHistory.class);

    static final String FILE = "userdata/slowkicks.json";

    static final int MAX_SIZE = 10000;

    /** One action. {@code speed} and {@code minSpeed} are in bytes per second, {@code time} in ms. */
    record Entry(String user, String release, String file, long speed, long minSpeed, String action, long time) {
    }

    private static final class Content {
        private int v = 1;
        private List<Entry> entries = new ArrayList<>();
    }

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final File _file;

    private int _size;

    private List<Entry> _entries;

    KickHistory(File file) {
        _file = file;
    }

    /**
     * @return the number of entries kept for this value of history.size, 0 = off
     */
    static int parseSize(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            int size = Integer.parseInt(value.trim());
            if (size >= 0 && size <= MAX_SIZE) {
                return size;
            }
        } catch (NumberFormatException e) {
            // logged below
        }
        logger.warn("Invalid history.size={} in traffic.conf (use 0-{}), no kick history is kept", value, MAX_SIZE);
        return 0;
    }

    synchronized void setSize(int size) {
        _size = size;
    }

    synchronized boolean isEnabled() {
        return _size > 0;
    }

    synchronized void add(Entry entry) {
        if (_size <= 0) {
            return;
        }
        load();
        _entries.add(entry);
        while (_entries.size() > _size) {
            _entries.remove(0);
        }
        save();
    }

    /**
     * @param user only this user, null for everybody
     * @return at most {@code limit} entries, newest first
     */
    synchronized List<Entry> latest(String user, int limit) {
        load();
        List<Entry> result = new ArrayList<>();
        for (int i = _entries.size() - 1; i >= 0 && result.size() < limit; i--) {
            Entry entry = _entries.get(i);
            if (user == null || user.equals(entry.user())) {
                result.add(entry);
            }
        }
        return result;
    }

    private void load() {
        if (_entries != null) {
            return;
        }
        _entries = new ArrayList<>();
        if (!_file.isFile()) {
            return;
        }
        try {
            Content content = GSON.fromJson(Files.readString(_file.toPath(), StandardCharsets.UTF_8), Content.class);
            if (content != null && content.entries != null) {
                content.entries.stream().filter(e -> e != null && e.user() != null).forEach(_entries::add);
            }
        } catch (IOException | JsonParseException e) {
            // keep the unreadable file for the admin instead of overwriting it
            File aside = new File(_file.getPath() + ".bad");
            logger.error("Unable to read {}, moving it to {} and starting a new history", _file, aside, e);
            if (!_file.renameTo(aside)) {
                logger.error("Unable to move {}, it will be overwritten", _file);
            }
        }
    }

    private void save() {
        Content content = new Content();
        content.entries = _entries;
        try {
            File parent = _file.getAbsoluteFile().getParentFile();
            Files.createDirectories(parent.toPath());
            try (OutputStream out = new SafeFileOutputStream(_file)) {
                out.write(GSON.toJson(content).getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            logger.error("Unable to save the kick history to {}", _file, e);
        }
    }
}
