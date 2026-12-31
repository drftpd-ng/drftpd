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
package org.drftpd.mediainfo.slave;

import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfo;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfoStatus;
import org.drftpd.mediainfo.common.MediaInfo;
import org.drftpd.slave.Slave;
import org.drftpd.slave.protocol.SlaveProtocolCentral;
import org.drftpd.slave.vfs.Root;
import org.drftpd.slave.vfs.RootCollection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The replies to the master, with a script in place of MediaInfo. */
@EnabledOnOs({OS.LINUX, OS.MAC})
public class MediaInfoHandlerTest {

    private static Properties config;
    private static RootCollection roots;

    private static class FakeSlave extends Slave {
        private FakeSlave() throws Exception {
            super(null); // never called, the constructor of Slave connects to the master
        }

        @Override
        public Properties getConfig() {
            return config;
        }

        @Override
        public RootCollection getRoots() {
            return roots;
        }
    }

    @TempDir
    Path _dir;

    private Path _program;
    private SlaveProtocolCentral _central;

    @BeforeEach
    public void setUp() throws Exception {
        _dir = _dir.toRealPath();
        _program = _dir.resolve("mediainfo");
        config = new Properties();
        config.setProperty("mediainfo.path", _program.toString());
        config.setProperty("slave.timeout", "1000"); // the time for a file is never below 5 seconds
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        Slave slave = (Slave) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, FakeSlave.class);
        Path site = Files.createDirectory(_dir.resolve("site"));
        Files.writeString(site.resolve("a $(b); c.mkv"), "0123456789");
        roots = new RootCollection(slave, List.of(new Root(site.toString())));
        script("");
        _central = new SlaveProtocolCentral(slave);
    }

    /** @param file what the program does for a file, --version always works */
    private void script(String file) throws IOException {
        Files.writeString(_program, "#!/bin/sh\nif [ \"$1\" = --version ]; then echo 'MediaInfoLib - v26.05'; exit; fi\n"
                + file + "\n");
        assertTrue(_program.toFile().setExecutable(true));
    }

    private MediaInfo ask() {
        return ((AsyncResponseMediaInfo) _central.handleCommand(
                new AsyncCommandArgument("01", "mediaInfo", "/a $(b); c.mkv"))).getMediaInfo();
    }

    /** What SITE DOCTOR asks. */
    private AsyncResponseMediaInfoStatus status() {
        return (AsyncResponseMediaInfoStatus) _central.handleCommand(
                new AsyncCommandArgument("02", "mediaInfoStatus", ""));
    }

    @Test
    public void theFileIsRead() throws Exception {
        script("printf 'General\\nComplete name : %s\\nFormat : Matroska\\n\\nAudio\\nLanguage : German\\n' \"$1\"");
        MediaInfo info = ask();
        assertNotNull(info);
        assertEquals("German", info.getAudioInfos().getFirst().get("Language"));
        assertEquals(_dir.resolve("site").resolve("a $(b); c.mkv").toString(), info.getGeneralInfo().get("Complete name"),
                "the name is handed over as it is");
    }

    @Test
    public void aProgramThatFailsGivesNothing() throws Exception {
        script("echo General; exit 1");
        assertNull(ask());
    }

    @Test
    public void aProgramThatHangsIsStopped() throws Exception {
        script("sleep 600");
        long start = System.nanoTime();
        assertNull(ask());
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(25).toNanos());
        script("printf 'General\\nFormat : Matroska\\n'");
        assertNotNull(ask(), "it is used again for the next file");
    }

    @Test
    public void aProgramThatDisappearedGivesNothing() throws Exception {
        assertEquals("26.05", status().getVersion());
        assertNull(status().getProblem());
        Files.delete(_program);
        assertNull(ask());
        assertEquals("mediainfo.path=" + _program + " does not exist", status().getProblem());
    }
}
