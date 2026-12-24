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
package org.drftpd.master.glftpd;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The files of a glftpd installation, read and never written: glftpd.conf, the passwd and group files, and
 * the userfiles and groupfiles.
 * <p>
 * Formats: glftpd.docs (https://www.glftpd.io/latest/docs/glftpd.docs) for glftpd.conf, etc/passwd
 * (username:passwd:UID:GID:MM-DD-YY:homedir:unused) and etc/group (groupname:description:GID:unused).
 */
public final class GlftpdSite {

    /** A line of a file with its number, starting at 1. Comments and empty lines are not kept. */
    public record Line(int number, String text) {
    }

    /** A line of etc/passwd. The hash is only ever used to import the password, it is never printed. */
    public record PasswdEntry(int line, String name, String hash, int gid, String home) {
        @Override
        public String toString() {
            return "PasswdEntry[line=" + line + ", name=" + name + "]";
        }
    }

    /** A line of etc/group. */
    public record GroupEntry(int line, String name, String description, int gid) {
    }

    private static final long MAX_FILE_SIZE = 4L * 1024 * 1024;

    final List<Line> conf = new ArrayList<>();
    final Map<String, PasswdEntry> passwd = new LinkedHashMap<>();
    final Map<String, GroupEntry> groups = new LinkedHashMap<>();
    final Map<String, List<Line>> userFiles = new TreeMap<>();
    final Map<String, List<Line>> groupFiles = new TreeMap<>();
    /** What could not be read, as report items */
    final List<GlftpdPlan.Item> problems = new ArrayList<>();

    private GlftpdSite() {
    }

    /**
     * @param confFile glftpd.conf
     * @param root     the directory which was the rootpath of glftpd, with etc/ and ftp-data/ in it
     */
    public static GlftpdSite load(Path confFile, Path root) throws IOException {
        GlftpdSite site = new GlftpdSite();
        site.conf.addAll(read(confFile));
        String rootpath = site.directive("rootpath", "");
        Path base = root.toAbsolutePath().normalize();
        Path passwdFile = site.locate(base, rootpath, site.directive("pwd_path", "/etc/passwd"));
        Path groupFile = site.locate(base, rootpath, site.directive("grp_path", "/etc/group"));
        Path data = site.locate(base, rootpath, site.directive("datapath", "/ftp-data"));
        if (passwdFile != null) {
            site.readPasswd(passwdFile);
        }
        if (groupFile != null) {
            site.readGroups(groupFile);
        }
        if (data != null) {
            site.readDirectory(data.resolve("users"), "users", site.userFiles);
            site.readDirectory(data.resolve("groups"), "groups", site.groupFiles);
        }
        return site;
    }

    /**
     * @return the directory to use when none is given: the one of glftpd.conf if it holds the files,
     * otherwise the rootpath named in glftpd.conf
     */
    static Path defaultRoot(Path confFile) throws IOException {
        Path dir = confFile.toAbsolutePath().getParent();
        if (Files.isDirectory(dir.resolve("ftp-data")) || Files.isDirectory(dir.resolve("etc"))) {
            return dir;
        }
        for (Line line : read(confFile)) {
            String[] words = line.text().split("\\s+");
            if (words.length == 2 && words[0].equalsIgnoreCase("rootpath")) {
                return Path.of(words[1]);
            }
        }
        return dir;
    }

    private String directive(String key, String fallback) {
        for (Line line : conf) {
            String[] words = line.text().split("\\s+");
            if (words.length >= 2 && words[0].equalsIgnoreCase(key)) {
                return words[1];
            }
        }
        return fallback;
    }

    /*
     * Paths of glftpd.conf are relative to the rootpath, some sites write them with it. Nothing outside
     * of the given directory is read.
     */
    private Path locate(Path root, String rootpath, String path) {
        String relative = path;
        if (rootpath.length() > 1 && relative.startsWith(rootpath + "/")) {
            relative = relative.substring(rootpath.length());
        }
        while (relative.startsWith("/")) {
            relative = relative.substring(1);
        }
        Path result = root.resolve(relative).normalize();
        if (!result.startsWith(root)) {
            problem("glftpd.conf", 0, "path " + path + " leads outside of " + root + ", not read");
            return null;
        }
        return result;
    }

    private void readPasswd(Path file) {
        for (Line line : readOrReport(file, "etc/passwd")) {
            String[] f = line.text().split(":", -1);
            // the line holds a password hash: it is named by its number only
            if (f.length < 6 || f[0].isEmpty()) {
                problem("etc/passwd", line.number(), "not a passwd line, not converted");
                continue;
            }
            if (passwd.putIfAbsent(f[0], new PasswdEntry(line.number(), f[0], f[1], number(f[3]), f[5])) != null) {
                problem("etc/passwd", line.number(), "second line for user " + f[0] + ", not converted");
            }
        }
    }

    private void readGroups(Path file) {
        for (Line line : readOrReport(file, "etc/group")) {
            String[] f = line.text().split(":", -1);
            if (f.length < 3 || f[0].isEmpty()) {
                problem("etc/group", line.number(), "not a group line, not converted: " + line.text());
                continue;
            }
            if (groups.putIfAbsent(f[0], new GroupEntry(line.number(), f[0], f[1], number(f[2]))) != null) {
                problem("etc/group", line.number(), "second line for group " + f[0] + ", not converted");
            }
        }
    }

    private static int number(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void readDirectory(Path dir, String label, Map<String, List<Line>> into) {
        if (!Files.isDirectory(dir)) {
            problem("ftp-data/" + label, 0, "directory not found: " + dir);
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                // default.user, default.group and other templates
                if (!Files.isRegularFile(file) || name.startsWith("default.")) {
                    continue;
                }
                into.put(name, readOrReport(file, "ftp-data/" + label + "/" + name));
            }
        } catch (IOException e) {
            problem("ftp-data/" + label, 0, "not readable: " + e.getMessage());
        }
    }

    private List<Line> readOrReport(Path file, String label) {
        try {
            return read(file);
        } catch (IOException e) {
            problem(label, 0, "not readable: " + e.getClass().getSimpleName());
            return new ArrayList<>();
        }
    }

    private void problem(String source, int line, String text) {
        problems.add(new GlftpdPlan.Item(GlftpdPlan.Level.NONE, source, line, text));
    }

    private static List<Line> read(Path file) throws IOException {
        if (Files.size(file) > MAX_FILE_SIZE) {
            throw new IOException("File too large: " + file);
        }
        List<Line> lines = new ArrayList<>();
        int number = 0;
        // ISO 8859-1 reads any byte, glftpd has no character set
        for (String text : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
            number++;
            String trimmed = text.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                lines.add(new Line(number, trimmed));
            }
        }
        return lines;
    }
}
