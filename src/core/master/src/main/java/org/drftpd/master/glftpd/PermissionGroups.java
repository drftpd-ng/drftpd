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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The group names which the configuration of DrFTPD gives rights to ("=group" in a permission), read from the
 * files which are loaded: X.conf, or X.conf.dist where there is no X.conf. A group of another site which got
 * one of these names would get those rights.
 */
public final class PermissionGroups {

    private static final Pattern GROUP = Pattern.compile("(?:^|[\\s=])!?=([A-Za-z0-9_.\\-]+)");

    private PermissionGroups() {
    }

    /**
     * @return the group name in lower case to the file which names it
     */
    public static Map<String, String> read(Path config) throws IOException {
        List<Path> files;
        try (Stream<Path> paths = Files.walk(config)) {
            files = paths.filter(Files::isRegularFile).filter(PermissionGroups::isLoaded).sorted().toList();
        }
        Map<String, String> groups = new HashMap<>();
        for (Path file : files) {
            // not UTF-8: only ASCII matters here, and every byte can be read
            for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
                String text = line.trim();
                if (text.startsWith("#") || text.startsWith("help")) {
                    continue;
                }
                Matcher matcher = GROUP.matcher(text);
                while (matcher.find()) {
                    groups.putIfAbsent(matcher.group(1).toLowerCase(Locale.ROOT),
                            config.relativize(file).toString().replace('\\', '/'));
                }
            }
        }
        return groups;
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
