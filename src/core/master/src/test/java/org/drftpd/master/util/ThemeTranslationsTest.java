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
package org.drftpd.master.util;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PropertyResourceBundle;
import java.util.ResourceBundle;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Checks the shipped translations against the .theme.default files of the master and of all plugins: a key or a
 * variable that is changed in a default file must be changed in the translations too.
 */
public class ThemeTranslationsTest {
    private static final Path THEMES = Path.of("src/main/resources/master/config/themes");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{[^}]*}");

    /** File name without .default, and the files: core and trial both have an IRC grouptop.theme.default. */
    private static Map<String, List<Path>> defaults(String kind) throws IOException {
        // The module directory is src/core/master
        Path sources = Path.of("").toAbsolutePath().getParent().getParent();
        try (Stream<Path> files = Files.walk(sources)) {
            return files.filter(f -> f.toString().replace('\\', '/')
                            .contains("/src/main/resources/master/config/themes/" + kind + "/"))
                    .filter(f -> f.toString().endsWith(".theme.default"))
                    .collect(Collectors.groupingBy(f -> f.getFileName().toString().replace(".default", "")));
        }
    }

    /** Read the way the server does it, some default files are not UTF-8. */
    private static ResourceBundle load(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return new PropertyResourceBundle(in);
        }
    }

    private static String problem(ResourceBundle english, String key, String text) {
        if (!english.containsKey(key)) {
            return "unknown key " + key;
        }
        String original = english.getString(key);
        if (!variables(original).equals(variables(text))) {
            return "other variables in " + key;
        }
        return original.lines().count() == text.lines().count() ? null : "other number of lines in " + key;
    }

    private static List<String> variables(String text) {
        List<String> found = new ArrayList<>();
        Matcher m = VARIABLE.matcher(text);
        while (m.find()) {
            found.add(m.group());
        }
        found.sort(null);
        return found;
    }

    @Test
    public void germanFtp() throws IOException {
        translationsMatchTheDefaults("german", "ftp");
    }

    @Test
    public void germanIrc() throws IOException {
        translationsMatchTheDefaults("german", "irc");
    }

    @Test
    public void frenchFtp() throws IOException {
        translationsMatchTheDefaults("french", "ftp");
    }

    @Test
    public void frenchIrc() throws IOException {
        translationsMatchTheDefaults("french", "irc");
    }

    private static void translationsMatchTheDefaults(String language, String kind) throws IOException {
        Map<String, List<Path>> defaults = defaults(kind);
        Map<String, Path> translations = new HashMap<>();
        try (Stream<Path> files = Files.list(THEMES.resolve(language).resolve(kind))) {
            files.forEach(f -> translations.put(f.getFileName().toString(), f));
        }
        assertFalse(translations.isEmpty());

        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, Path> translation : translations.entrySet()) {
            String name = translation.getKey();
            if (!defaults.containsKey(name)) {
                problems.add(name + ": there is no " + name + ".default");
                continue;
            }
            // Clients read the control connection in different charsets
            if (!Files.readString(translation.getValue(), StandardCharsets.ISO_8859_1).chars().allMatch(c -> c < 127)) {
                problems.add(name + ": not only ASCII");
            }
            ResourceBundle translated = load(translation.getValue());
            for (String key : translated.keySet()) {
                String found = null;
                for (Path file : defaults.get(name)) {
                    found = problem(load(file), key, translated.getString(key));
                    if (found == null) {
                        break;
                    }
                }
                if (found != null) {
                    problems.add(name + ": " + found);
                }
            }
        }
        assertEquals(List.of(), problems);
    }
}
