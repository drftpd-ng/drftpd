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
package org.drftpd.zipscript.slave.mp3;

import org.drftpd.zipscript.common.mp3.MP3Info;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

public class ZipscriptMP3HandlerTest {

    @TempDir
    Path tmp;

    @Test
    public void parserReportsInvalidMp3WithDedicatedException() throws IOException {
        Path file = tmp.resolve("not-an.mp3");
        Files.writeString(file, "This is not an MP3 file content.");

        assertThrows(InvalidMP3Exception.class, () -> new MP3Parser(file.toFile()).getMP3Info());
    }

    @Test
    public void invalidMp3ReturnsNull() throws IOException {
        Path file = tmp.resolve("not-an.mp3");
        Files.writeString(file, "This is not an MP3 file content.");

        // The handler is not wired to a slave here, only the file-based method is tested
        ZipscriptMP3Handler handler = new ZipscriptMP3Handler(null);

        assertNull(handler.getMP3InfoFromFile(file.toFile()));
    }

    @Test
    public void aTagThatClaimsToBeHugeIsNotLoaded() throws Exception {
        Path file = tmp.resolve("huge-tag.mp3");
        byte[] data = new byte[2010];
        byte[] tag = {'I', 'D', '3', 3, 0, 0, 0x7f, 0x7f, 0x7f, 0x7f}; // 256 MB
        System.arraycopy(tag, 0, data, 0, tag.length);
        Files.write(file, data);
        ZipscriptMP3Handler handler = new ZipscriptMP3Handler(null);
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();

        long before = threads.getCurrentThreadAllocatedBytes();
        assertNull(handler.getMP3InfoFromFile(file.toFile()));

        assertTrue(threads.getCurrentThreadAllocatedBytes() - before < 10_000_000L);
    }

    @Test
    public void framesAfterATagAreRead() throws Exception {
        Path file = tmp.resolve("tagged.mp3");
        int tag = 10 + 300; // header + size
        int frame = 417; // MPEG-1 layer III, 128 kbit/s, 44.1 kHz
        byte[] data = new byte[tag + 5 * frame];
        System.arraycopy(new byte[]{'I', 'D', '3', 3, 0, 0, 0, 0, 2, 44}, 0, data, 0, 10);
        for (int i = 0; i < 5; i++) {
            System.arraycopy(new byte[]{(byte) 0xff, (byte) 0xfb, (byte) 0x90, 0}, 0, data, tag + i * frame, 4);
        }
        Files.write(file, data);

        MP3Info info = new ZipscriptMP3Handler(null).getMP3InfoFromFile(file.toFile());

        assertEquals(128000, info.getBitrate());
        assertEquals("44.1 kHz", info.getSamplerate());
    }

    @Test
    public void otherIOErrorsArePropagated() {
        ZipscriptMP3Handler handler = new ZipscriptMP3Handler(null);

        assertThrows(FileNotFoundException.class,
                () -> handler.getMP3InfoFromFile(tmp.resolve("missing.mp3").toFile()));
    }
}
