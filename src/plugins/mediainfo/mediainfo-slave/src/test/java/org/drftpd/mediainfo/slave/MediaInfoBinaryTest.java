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

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.drftpd.mediainfo.common.BoundedCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class MediaInfoBinaryTest {

    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private static final String GOOD = "MediaInfo Command line, \nMediaInfoLib - v26.05\n";

    @TempDir
    Path _dir;

    private final Map<String, String> _env = new HashMap<>();
    private final List<String> _started = new ArrayList<>();
    private long _now;
    private String _output = GOOD;
    private int _exitCode;

    @BeforeEach
    public void setUp() {
        _env.put("PATH", _dir.toString());
    }

    private MediaInfoBinary binary(String configured) {
        return new MediaInfoBinary(configured, WINDOWS, _env::get, program -> {
            // a MediaInfo installed on the machine that runs the tests is not wanted here
            if (!Path.of(program).startsWith(_dir)) {
                throw new IOException("not part of the test");
            }
            _started.add(program);
            return new BoundedCommand.Result(_exitCode, _output);
        }, () -> _now);
    }

    private Path install(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path file = Files.writeString(dir.resolve(WINDOWS ? "mediainfo.exe" : "mediainfo"), "program");
        assertTrue(file.toFile().setExecutable(true));
        return file;
    }

    @Test
    public void foundInThePathAndStartedOnlyOnce() throws Exception {
        Path file = install(_dir);
        MediaInfoBinary binary = binary(null);
        for (int i = 0; i < 100; i++) {
            _now += MediaInfoBinary.RECHECK_NANOS;
            assertEquals(new MediaInfoBinary.Status(file.toString(), "26.05", null), binary.status());
        }
        assertEquals(1, _started.size());
    }

    @Test
    public void installedLater() throws Exception {
        MediaInfoBinary binary = binary(null);
        assertFalse(binary.status().works());
        install(_dir);
        _now += MediaInfoBinary.RECHECK_NANOS - 1;
        assertFalse(binary.status().works(), "not looked for again within a minute");
        assertEquals(0, _started.size());
        _now += 1;
        assertTrue(binary.status().works());
    }

    @Test
    public void disappearsAndComesBack() throws Exception {
        Path file = install(_dir);
        MediaInfoBinary binary = binary(null);
        assertTrue(binary.status().works());
        Files.delete(file);
        assertFalse(binary.status().works(), "noticed at once");
        install(_dir);
        _now += MediaInfoBinary.RECHECK_NANOS;
        assertTrue(binary.status().works());
    }

    @Test
    public void anUpdateChangesTheVersion() throws Exception {
        Path file = install(_dir);
        MediaInfoBinary binary = binary(null);
        assertEquals("26.05", binary.status().version());
        _output = GOOD.replace("26.05", "26.12");
        assertTrue(file.toFile().setLastModified(1_000_000_000_000L));
        assertEquals("26.12", binary.status().version());
    }

    @Test
    public void aProgramThatDoesNotWorkIsMissing() throws Exception {
        install(_dir);
        _exitCode = 127;
        _output = "error while loading shared libraries: libmediainfo.so.0\nmore";
        String problem = binary(null).status().problem();
        assertTrue(problem.contains("--version ended with exit code 127 (error while loading shared libraries: "
                + "libmediainfo.so.0)"), problem);

        _exitCode = 0;
        _output = "something else";
        problem = binary(null).status().problem();
        assertTrue(problem.contains("is not MediaInfo (something else)"), problem);

        _output = "MediaInfo of a later time";
        assertEquals("", binary(null).status().version(), "works without a version");
    }

    @Test
    public void theNextOneInThePathIsUsedWhenTheFirstDoesNotWork() throws Exception {
        Path broken = Files.createDirectory(_dir.resolve("broken"));
        install(broken);
        Path good = install(_dir.resolve("good"));
        _env.put("PATH", broken + (WINDOWS ? ";" : ":") + good.getParent());
        MediaInfoBinary binary = new MediaInfoBinary(null, WINDOWS, _env::get, program -> {
            if (program.startsWith(broken.toString())) {
                throw new IOException("no result within 5 seconds");
            }
            return new BoundedCommand.Result(0, GOOD);
        }, () -> _now);
        assertEquals(good.toString(), binary.status().path());
    }

    @Test
    public void aWrongSettingIsNotReplacedByTheSearch() throws Exception {
        install(_dir);
        assertEquals("mediainfo.path=/no/such/mediainfo does not exist",
                binary("/no/such/mediainfo").status().problem());
        assertEquals("mediainfo.path=" + _dir + " is a directory, not the program",
                binary(_dir.toString()).status().problem());
        assertEquals(0, _started.size());
        assertTrue(binary("  ").status().works(), "an empty setting means search");
    }

    @Test
    public void theSettingIsUsedInsteadOfThePath() throws Exception {
        install(_dir);
        Path other = install(_dir.resolve("other"));
        assertEquals(other.toString(), binary(" " + other + " ").status().path());
        Files.delete(other);
        assertFalse(binary(other.toString()).status().works());
    }

    @Test
    public void aFailedStartIsCheckedAgainAfterAMinute() throws Exception {
        install(_dir);
        MediaInfoBinary binary = binary(null);
        MediaInfoBinary.Status used = binary.status();
        binary.failed(used, "can't be started: no memory");
        assertTrue(binary.status().problem().endsWith("can't be started: no memory"));
        _now += MediaInfoBinary.RECHECK_NANOS;
        assertTrue(binary.status().works());
        binary.failed(used, "a late report about the time before");
        assertTrue(binary.status().works());
    }

    @Test
    public void onlyChangesAreLogged() throws Exception {
        List<String> lines = new ArrayList<>();
        AbstractAppender appender = new AbstractAppender("test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                lines.add(event.getLevel() + " " + event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        Logger logger = (Logger) LogManager.getLogger(MediaInfoBinary.class);
        Level before = logger.getLevel();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        try {
            MediaInfoBinary binary = binary(null);
            for (int i = 0; i < 10; i++) {
                binary.status();
                _now += MediaInfoBinary.RECHECK_NANOS;
            }
            assertEquals(1, lines.size(), lines.toString());
            assertTrue(lines.getFirst().startsWith("WARN MediaInfo does not work on this slave ("), lines.getFirst());
            install(_dir);
            binary.status();
            assertEquals(2, lines.size(), lines.toString());
            assertTrue(lines.getLast().startsWith("INFO Using MediaInfo 26.05: "), lines.getLast());
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(before);
        }
    }

    @Test
    public void placesOnLinux() {
        Map<String, String> env = Map.of("PATH", "/home/me/bin:/usr/bin::.:bin:/opt/x/");
        assertEquals(List.of("/home/me/bin/mediainfo", "/usr/bin/mediainfo", "/opt/x/mediainfo",
                        "/usr/local/bin/mediainfo", "/opt/homebrew/bin/mediainfo", "/opt/local/bin/mediainfo",
                        "/usr/pkg/bin/mediainfo"),
                List.copyOf(MediaInfoBinary.candidates(false, env::get)));
        assertTrue(MediaInfoBinary.candidates(false, name -> null).contains("/usr/bin/mediainfo"));
    }

    @Test
    public void placesOnWindows() {
        Map<String, String> env = Map.of("PATH", "C:\\Windows\\;\"D:\\My Tools\";.;tools;\\\\nas\\bin;C:/x",
                "LOCALAPPDATA", "C:\\Users\\me\\AppData\\Local", "ProgramFiles", "C:\\Program Files");
        List<String> places = List.copyOf(MediaInfoBinary.candidates(true, env::get));
        assertEquals(List.of("C:\\Windows\\mediainfo.exe", "D:\\My Tools\\mediainfo.exe", "\\\\nas\\bin\\mediainfo.exe",
                "C:/x\\mediainfo.exe", "C:\\Users\\me\\AppData\\Local\\Microsoft\\WinGet\\Links\\mediainfo.exe",
                "C:\\Program Files\\WinGet\\Links\\mediainfo.exe"), places.subList(0, 6));
        assertEquals(7, places.size(), "and the directory of the slave: " + places);
    }

    @Test
    public void placesOfChocolateyAndScoop() {
        Map<String, String> env = Map.of("ProgramData", "C:\\ProgramData", "USERPROFILE", "C:\\Users\\me");
        assertEquals(List.of("C:\\ProgramData\\chocolatey\\bin\\mediainfo.exe",
                        "C:\\Users\\me\\scoop\\apps\\mediainfo\\current\\mediainfo.exe"),
                List.copyOf(MediaInfoBinary.candidates(true, env::get)).subList(0, 2));
    }

    /** winget makes a link only when it may; without it, the program is in the directory of its package. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    public void theWingetPackageIsFound() throws Exception {
        Path file = install(_dir.resolve("Microsoft\\WinGet\\Packages\\MediaArea.MediaInfo_Microsoft.Winget.Source_x"));
        install(_dir.resolve("Microsoft\\WinGet\\Packages\\MediaArea.MediaInfo.GUI_Microsoft.Winget.Source_x"));
        _env.clear();
        _env.put("LOCALAPPDATA", _dir.toString());
        assertEquals(file.toString(), binary(null).status().path());
    }

    @Test
    public void programsWithAWindowAndBatchFilesAreNotStarted() throws Exception {
        Path window = Files.write(_dir.resolve("mediainfo.exe"), exe(2));
        Path console = Files.write(_dir.resolve("console.exe"), exe(3));
        assertTrue(MediaInfoBinary.isWindowProgram(window.toFile()));
        assertFalse(MediaInfoBinary.isWindowProgram(console.toFile()));
        assertFalse(MediaInfoBinary.isWindowProgram(Files.writeString(_dir.resolve("short"), "MZ").toFile()));

        Path batch = Files.writeString(_dir.resolve("mediainfo.BAT"), "@echo off");
        for (Path p : List.of(window, console, batch)) {
            assertTrue(p.toFile().setExecutable(true));
        }
        MediaInfoBinary.VersionCommand never = program -> {
            throw new AssertionError(program);
        };
        for (Path p : List.of(window, batch)) {
            String problem = new MediaInfoBinary(p.toString(), true, _env::get, never, () -> _now).status().problem();
            assertTrue(problem.contains(p == batch ? "is a batch file" : "command line version (CLI) is needed"), problem);
        }
    }

    /** The smallest file with the field that tells whether a Windows program has a window (2) or not (3). */
    private static byte[] exe(int subsystem) {
        ByteBuffer b = ByteBuffer.allocate(0x80 + 4 + 20 + 70).order(ByteOrder.LITTLE_ENDIAN);
        b.put(0, (byte) 'M').put(1, (byte) 'Z').putInt(0x3C, 0x80);
        b.putShort(0x80 + 4 + 20 + 68, (short) subsystem);
        return b.array();
    }

    /** The whole way with real programs: found, hanging, failing, not executable. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    public void realPrograms() throws Exception {
        Path file = script("printf 'MediaInfo Command line, \\nMediaInfoLib - v26.01\\n'");
        assertEquals("26.01", new MediaInfoBinary(file.toString()).status().version());

        script("exit 4");
        assertTrue(new MediaInfoBinary(file.toString()).status().problem().contains("exit code 4"));

        script("sleep 600");
        long start = System.nanoTime();
        MediaInfoBinary.Status status = new MediaInfoBinary(file.toString()).status();
        assertTrue(status.problem().contains("no result within 5 seconds"), status.problem());
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(20).toNanos());

        assertTrue(file.toFile().setExecutable(false));
        assertTrue(new MediaInfoBinary(file.toString()).status().problem().contains("is not executable"));

        Files.writeString(file, "no program at all");
        assertTrue(file.toFile().setExecutable(true));
        assertFalse(new MediaInfoBinary(file.toString()).status().works());
        assertNull(new MediaInfoBinary(file.toString()).status().path());
    }

    private Path script(String command) throws IOException {
        Path file = Files.writeString(_dir.resolve("mediainfo"), "#!/bin/sh\n" + command + "\n");
        assertTrue(file.toFile().setExecutable(true));
        return file;
    }
}
