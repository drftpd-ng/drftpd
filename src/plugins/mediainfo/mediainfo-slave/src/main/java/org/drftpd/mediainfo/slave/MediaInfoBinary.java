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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.mediainfo.common.BoundedCommand;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the MediaInfo command line program and remembers the result.
 * <p>
 * The program is mediainfo.path of slave.conf, or else the first one that works in the PATH and in the places where
 * packages put it. A program that works is not started again to check it: it is only looked at whether its file is
 * still the same. While there is none, it is looked for again once a minute at most, so MediaInfo can be installed
 * without a restart of the slave.
 */
final class MediaInfoBinary {

    private static final Logger logger = LogManager.getLogger(MediaInfoBinary.class);

    static final String SETTING = "mediainfo.path";

    static final long RECHECK_NANOS = Duration.ofMinutes(1).toNanos();

    /** Time for one program to answer --version. */
    static final Duration CHECK_TIMEOUT = Duration.ofSeconds(5);

    /** No other program is tried after this time. */
    private static final long SEARCH_NANOS = Duration.ofSeconds(5).toNanos();

    private static final Pattern VERSION = Pattern.compile("MediaInfoLib - v?([0-9][0-9A-Za-z.]*)");

    /**
     * @param path    the program, null when there is none that works
     * @param version its version, empty when it did not tell one, null when there is no program
     * @param problem why there is none, null when it works
     */
    record Status(String path, String version, String problem) {
        boolean works() {
            return problem == null;
        }
    }

    /** Runs {@code <program> --version}. Seam for tests. */
    interface VersionCommand {
        BoundedCommand.Result run(String program) throws IOException;
    }

    private final String _configured;
    private final boolean _windows;
    private final UnaryOperator<String> _env;
    private final VersionCommand _command;
    private final LongSupplier _nanoTime;

    private Status _status;
    private long _checkedAt;
    private long _fileTime;

    /** @param configured the value of mediainfo.path, null or blank to search */
    MediaInfoBinary(String configured) {
        this(configured, System.getProperty("os.name").startsWith("Windows"), System::getenv,
                program -> BoundedCommand.run(CHECK_TIMEOUT, true, program, "--version"), System::nanoTime);
    }

    MediaInfoBinary(String configured, boolean windows, UnaryOperator<String> env, VersionCommand command,
                    LongSupplier nanoTime) {
        _configured = configured == null || configured.isBlank() ? null : configured.trim();
        _windows = windows;
        _env = env;
        _command = command;
        _nanoTime = nanoTime;
    }

    synchronized Status status() {
        if (_status != null) {
            if (_status.works()) {
                File file = new File(_status.path());
                if (file.isFile() && file.lastModified() == _fileTime) {
                    return _status;
                }
            } else if (_nanoTime.getAsLong() - _checkedAt < RECHECK_NANOS) {
                return _status;
            }
        }
        update(_configured != null ? check(new File(_configured).getAbsolutePath()) : search());
        return _status;
    }

    /** To be called when the program could not be started for a file: it is checked again in a minute. */
    synchronized void failed(Status used, String problem) {
        if (used == _status) {
            update(missing(used.path() + " " + problem));
        }
    }

    /** Only a change is logged, not every check. */
    private void update(Status status) {
        Status before = _status;
        _status = status;
        _checkedAt = _nanoTime.getAsLong();
        if (status.works()) {
            _fileTime = new File(status.path()).lastModified();
            if (!status.equals(before)) {
                logger.info("Using MediaInfo {}: {}", status.version(), status.path());
            }
        } else if (!status.equals(before)) {
            logger.warn("MediaInfo does not work on this slave ({}). The slave works without it, but there will be no"
                    + " media info (video, audio, subtitles) for the files on it. To get it, set deps.install=true in"
                    + " slave.conf and restart the slave, run install-deps.sh (install-deps.bat on Windows) in its"
                    + " directory, or install the command line version of MediaInfo (https://mediaarea.net/en/MediaInfo)"
                    + " yourself and set {} in slave.conf when it is not found. An installed MediaInfo is found within a minute, without a restart",
                    status.problem(), SETTING);
        }
    }

    private Status search() {
        long start = _nanoTime.getAsLong();
        List<String> problems = new ArrayList<>();
        for (String candidate : candidates(_windows, _env)) {
            if (new File(candidate).isFile()) {
                Status status = check(candidate);
                if (status.works()) {
                    return status;
                }
                problems.add(status.problem());
                if (_nanoTime.getAsLong() - start >= SEARCH_NANOS) {
                    break;
                }
            }
        }
        return missing(problems.isEmpty() ? "it is not in the PATH of the slave or in the usual places"
                : String.join("; ", problems));
    }

    private Status check(String path) {
        String problem = unusable(path);
        if (problem != null) {
            return missing(name(path) + " " + problem);
        }
        try {
            BoundedCommand.Result result = _command.run(path);
            if (result.exitCode() != 0) {
                problem = "--version ended with exit code " + result.exitCode() + firstLine(result.output());
            } else if (!result.output().toLowerCase(Locale.ROOT).contains("mediainfo")) {
                problem = "is not MediaInfo" + firstLine(result.output());
            } else {
                Matcher m = VERSION.matcher(result.output());
                return new Status(path, m.find() ? m.group(1) : "", null);
            }
        } catch (BoundedCommand.StartException e) {
            problem = "can't be started: " + e.getMessage();
        } catch (IOException e) {
            problem = "--version: " + e.getMessage();
        }
        return missing(name(path) + " " + problem);
    }

    /** @return why the program can't be used, found without starting it, or null */
    private String unusable(String path) {
        File file = new File(path);
        if (file.isDirectory()) {
            return "is a directory, not the program";
        }
        if (!file.isFile()) {
            return "does not exist";
        }
        if (!file.canExecute()) {
            return "is not executable";
        }
        if (_windows) {
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".bat") || lower.endsWith(".cmd")) {
                // Windows runs these through cmd.exe, which would interpret characters in the names of uploaded files
                return "is a batch file, it must be the program itself";
            }
            if (isWindowProgram(file)) {
                return "is the MediaInfo with a window, the command line version (CLI) is needed";
            }
        }
        return null;
    }

    private String name(String path) {
        return _configured == null ? path : SETTING + "=" + _configured;
    }

    private static Status missing(String problem) {
        return new Status(null, null, problem);
    }

    private static String firstLine(String output) {
        String line = output.lines().filter(l -> !l.isBlank()).findFirst().orElse("").trim();
        return line.isEmpty() ? "" : " (" + (line.length() > 150 ? line.substring(0, 150) + "..." : line) + ")";
    }

    /**
     * The installer of the MediaInfo with a window uses the same file name. Started with --version it opens the
     * window and does not end, so it must be recognized before it is started.
     */
    static boolean isWindowProgram(File exe) {
        try (RandomAccessFile file = new RandomAccessFile(exe, "r")) {
            if (file.readUnsignedByte() != 'M' || file.readUnsignedByte() != 'Z') {
                return false;
            }
            file.seek(0x3C);
            long header = Integer.toUnsignedLong(Integer.reverseBytes(file.readInt()));
            // PE signature (4 bytes), file header (20 bytes), then the field Subsystem at 68 of the optional header
            file.seek(header + 4 + 20 + 68);
            return Short.reverseBytes(file.readShort()) == 2;
        } catch (IOException e) {
            return false;
        }
    }

    /** @return the places to look at, in this order. Relative entries of the PATH are left out. */
    static Set<String> candidates(boolean windows, UnaryOperator<String> env) {
        Set<String> dirs = new LinkedHashSet<>();
        String path = env.apply("PATH");
        if (path != null) {
            for (String dir : path.split(windows ? ";" : ":")) {
                dir = windows ? dir.replace("\"", "").trim() : dir;
                if (windows ? dir.matches("(?:[A-Za-z]:[\\\\/]|\\\\\\\\).*") : dir.startsWith("/")) {
                    dirs.add(dir);
                }
            }
        }
        if (windows) {
            // where winget puts it: a running slave does not see the PATH that winget changes
            String user = env.apply("LOCALAPPDATA");
            if (user != null) {
                wingetDirs(user + "\\Microsoft\\WinGet", dirs);
            }
            String programs = env.apply("ProgramFiles");
            if (programs != null) {
                wingetDirs(programs + "\\WinGet", dirs);
            }
            String data = env.apply("ProgramData");
            if (data != null) {
                dirs.add(data + "\\chocolatey\\bin");
            }
            String home = env.apply("USERPROFILE");
            if (home != null) {
                dirs.add(home + "\\scoop\\apps\\mediainfo\\current");
            }
            // Windows also looks in the directory of the slave when a program is started by its name
            dirs.add(new File("").getAbsolutePath());
        } else {
            // systemd, launchd and cron start the slave with a short PATH
            dirs.addAll(List.of("/usr/local/bin", "/usr/bin", "/opt/homebrew/bin", "/opt/local/bin", "/usr/pkg/bin"));
        }
        Set<String> files = new LinkedHashSet<>();
        for (String dir : dirs) {
            String separator = dir.endsWith("/") || windows && dir.endsWith("\\") ? "" : windows ? "\\" : "/";
            files.add(dir + separator + (windows ? "mediainfo.exe" : "mediainfo"));
        }
        return files;
    }

    private static void wingetDirs(String winget, Set<String> dirs) {
        dirs.add(winget + "\\Links");
        String[] packages = new File(winget + "\\Packages").list();
        if (packages != null) {
            Arrays.stream(packages).filter(p -> p.startsWith("MediaArea.MediaInfo_")).sorted()
                    .forEach(p -> dirs.add(winget + "\\Packages\\" + p));
        }
    }
}
