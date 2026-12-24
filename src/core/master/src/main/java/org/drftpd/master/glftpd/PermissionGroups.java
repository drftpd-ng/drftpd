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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemLoopException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The group and user names which the configuration of DrFTPD gives rights to ("=group" and "-user" in a
 * permission), read from the files which are loaded: X.conf, or X.conf.dist where there is no X.conf. A group
 * or a user of another site which got one of these names would get those rights.
 * <p>
 * "!=group" and "!-user" count too: in a rule where a match denies or requires something (denydownload,
 * userrejectinsecure, ...) they are an exemption.
 */
public final class PermissionGroups {

    private static final Logger logger = LogManager.getLogger(PermissionGroups.class);

    private static final Pattern GROUP = Pattern.compile("(?:^|[\\s=])!?=([A-Za-z0-9_.\\-]+)");

    private static final Pattern USER = Pattern.compile("(?:^|[\\s=])!?-([^\\s,;]+)");

    /**
     * @param groups group name in lower case to the file which names it
     * @param users  user name, as written, to the file which names it
     */
    public record Rights(Map<String, String> groups, Map<String, String> users) {
        public static final Rights NONE = new Rights(Map.of(), Map.of());
    }

    private PermissionGroups() {
    }

    /**
     * @throws IOException if a file or a directory can't be read, or if there is no permission file or no
     *                     command file: then nothing is known about the rights
     */
    public static Rights read(Path config) throws IOException {
        List<Path> files = files(config);
        List<String> names = files.stream().map(file -> name(config, file)).toList();
        if (names.stream().noneMatch(n -> n.equals("perms.conf") || n.equals("perms.conf.dist"))) {
            throw new IOException("there is no perms.conf in " + config);
        }
        if (names.stream().noneMatch(n -> n.startsWith("commands/"))) {
            throw new IOException("there is no command file in " + config.resolve("commands"));
        }
        Map<String, String> groups = new HashMap<>();
        Map<String, String> users = new HashMap<>();
        for (Path file : files) {
            for (String text : texts(file)) {
                Matcher matcher = GROUP.matcher(text);
                while (matcher.find()) {
                    groups.putIfAbsent(matcher.group(1).toLowerCase(Locale.ROOT), name(config, file));
                }
                matcher = USER.matcher(text);
                while (matcher.find()) {
                    users.putIfAbsent(matcher.group(1), name(config, file));
                }
            }
        }
        return new Rights(groups, users);
    }

    /*
     * What may hold a permission: the lines of the file, and the values which Properties reads from it, as the
     * files of plugins and several others are loaded that way ("key:-user", "key=\=group", a value continued
     * on the next line, unicode escapes). Which file is read how does not matter: too much is left out at worst.
     */
    private static List<String> texts(Path file) throws IOException {
        List<String> texts = new ArrayList<>();
        // not UTF-8: only ASCII matters here, and every byte can be read
        for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
            String text = line.trim();
            if (!text.startsWith("#") && !text.startsWith("help")) {
                texts.add(text);
            }
        }
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            properties.load(in);
        } catch (IllegalArgumentException e) {
            // a broken unicode escape: whoever loads this file with Properties can't either
            logger.debug("{} is not a properties file", file, e);
        }
        for (String key : properties.stringPropertyNames()) {
            if (!key.startsWith("help")) {
                texts.add(properties.getProperty(key));
            }
        }
        return texts;
    }

    private static String name(Path config, Path file) {
        return config.relativize(file).toString().replace('\\', '/');
    }

    /* links are followed: admins keep the configuration, or parts of it, somewhere else */
    private static List<Path> files(Path config) throws IOException {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(config, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                        if (attributes.isRegularFile() && isLoaded(file)) {
                            files.add(file);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                        // a link back to a directory which is being read already
                        if (e instanceof FileSystemLoopException) {
                            return FileVisitResult.CONTINUE;
                        }
                        throw e;
                    }
                });
        files.sort(null);
        return files;
    }

    private static boolean isLoaded(Path file) {
        // the files of glftpd copied for the import are not configuration of DrFTPD
        if (file.toString().replace('\\', '/').contains("/glftpd-import/")) {
            return false;
        }
        String name = file.getFileName().toString();
        if (name.endsWith(".conf")) {
            return true;
        }
        return name.endsWith(".conf.dist")
                && !Files.exists(file.resolveSibling(name.substring(0, name.length() - ".dist".length())));
    }
}
