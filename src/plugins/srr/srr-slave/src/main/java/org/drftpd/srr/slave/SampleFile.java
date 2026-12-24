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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;

/**
 * A sample that is opened for each read and closed again at once. Reading a sample takes up to 45 seconds, and Windows
 * refuses to rename a directory while a file in it is open: a PRE or a nuke meanwhile would fail. Every read checks
 * that it is still the same file.
 */
class SampleFile {

    private final Path _path;
    private final long _size;
    private final FileTime _modified;

    SampleFile(Path path) throws IOException {
        _path = path;
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
        _size = attributes.size();
        _modified = attributes.lastModifiedTime();
    }

    long size() {
        return _size;
    }

    /** Fills the buffer up to its limit from the given offset. */
    void read(long offset, ByteBuffer buffer) throws IOException {
        checkUnchanged();
        try (SeekableByteChannel channel = Files.newByteChannel(_path, StandardOpenOption.READ)) {
            channel.position(offset);
            read(channel, buffer);
        } catch (NoSuchFileException e) {
            throw changed();
        }
    }

    /** Everything that happens while the file is open. */
    void read(SeekableByteChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) {
                throw changed();
            }
        }
    }

    void checkUnchanged() throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(_path, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            throw changed();
        }
        if (attributes.size() != _size || !attributes.lastModifiedTime().equals(_modified)) {
            throw changed();
        }
    }

    private static SampleChangedException changed() {
        return new SampleChangedException("the sample was moved or changed while it was read");
    }
}
