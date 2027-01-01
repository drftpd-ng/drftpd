/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 3
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.drftpd.common.util;

import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Compares the configuration files of a site with the .dist and .theme.default files of the installed version, to
 * tell what its own files miss after an upgrade. Reads only, and never quotes a value of the site.
 * <p>
 * Used by SITE DOCTOR, and by drftpd-config-check before the first start of a new version. It works on the config
 * directory of a master and of a slave, and needs nothing but the JDK, so that it also runs when the master doesn't.
 */
public final class ConfigUpgradeCheck {

    public enum Level {
        /** Nothing to do, but good to know. */
        NOTE,
        /** The site may not work as the new version is meant to. */
        WARN,
        /** The file can't be loaded. */
        FAIL
    }

    /**
     * @param file    the file of the site, relative to the config directory, with forward slashes
     * @param message what was found
     * @param items   the settings or commands it is about, can be empty
     */
    public record Finding(Level level, String file, String message, List<String> items) {
    }

    private static final String DIST = ".dist";

    private static final String THEME = ".theme";

    /** Any commented line with a key, explanations such as "# x.type = The type" included. */
    private static final Pattern COMMENTED = Pattern.compile("^\\s*#[#\\s]*([A-Za-z0-9][\\w.-]*)\\s*=");

    /** A commented setting that only needs its # removed: no space before the =. */
    private static final Pattern OPTIONAL = Pattern.compile("^#[ \\t]?([A-Za-z0-9][\\w.-]*)=");

    /** A directive that is commented out in one of the {@link #DIRECTIVES} files. */
    private static final Pattern COMMENTED_DIRECTIVE = Pattern.compile("^#(\\w+)\\s");

    /** These files have lines such as "upload * *", without an = sign. */
    private static final Set<String> DIRECTIVES = Set.of("perms.conf", "ipsecurity.conf", "securepass.conf");

    /** A number, or the x, n or y that stands for one in the explanations. */
    private static final Pattern NUMBER = Pattern.compile("\\d+|[xnyXNY]");

    /** The keys of these files start with names that are chosen by the site or listed elsewhere. */
    private static final Set<String> ANY_KEY = Set.of("irc.announce.conf");

    private final Path _config;

    private final List<Finding> _findings = new ArrayList<>();

    private ConfigUpgradeCheck(Path config) {
        _config = config;
    }

    /**
     * @param config the config directory of a master or a slave
     * @return what was found. Empty when the site has no files of its own, or nothing to say about them
     * @throws IOException if the directory can't be read
     */
    public static List<Finding> run(Path config) throws IOException {
        // a link to a directory would not be walked
        ConfigUpgradeCheck check = new ConfigUpgradeCheck(config.toRealPath());
        try {
            check.check();
        } catch (UncheckedIOException e) {
            throw e.getCause(); // from Files.walk
        }
        return check._findings;
    }

    private void check() throws IOException {
        List<Path> files;
        // config/plugins and the like can be links, DrFTPD opens the files all the same
        try (Stream<Path> walk = Files.walk(_config, FileVisitOption.FOLLOW_LINKS)) {
            files = walk.filter(Files::isRegularFile).sorted().toList();
        }
        if (files.stream().noneMatch(file -> file.toString().endsWith(DIST))) {
            add(Level.FAIL, _config, "no .dist files here, copy the config directory of the new version first", List.of());
            return;
        }
        Set<Path> shipped = new HashSet<>();
        files.stream().filter(file -> file.toString().endsWith(DIST)).forEach(file -> shipped.add(file.getParent()));
        Path commands = _config.resolve("commands");
        Path themes = _config.resolve("themes");
        Path texts = themes.resolve("text");
        Map<Path, List<Path>> commandFiles = new TreeMap<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            if (file.startsWith(commands)) {
                // ftp and irc, each with commands of its own
                if (name.endsWith(".conf") || name.endsWith(".conf" + DIST)) {
                    Path directory = commands.resolve(commands.relativize(file).getName(0));
                    commandFiles.computeIfAbsent(directory, d -> new ArrayList<>()).add(file);
                }
            } else if (file.startsWith(texts)) {
                text(file, name);
            } else if (file.startsWith(themes)) {
                if (name.endsWith(THEME)) {
                    theme(file, themes);
                }
            } else if (name.endsWith(".conf") && shipped.contains(file.getParent())) {
                // a directory without any .dist is a backup or belongs to the site
                settings(file, name);
            }
        }
        for (List<Path> directory : commandFiles.values()) {
            commands(directory);
        }
    }

    private void add(Level level, Path file, String message, Collection<String> items) {
        _findings.add(new Finding(level, _config.relativize(file).toString().replace('\\', '/'), message, List.copyOf(items)));
    }

    /** Latin-1 as Properties does. It can read every byte, and the names looked for are ASCII. */
    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.ISO_8859_1);
    }

    private static Path withSuffix(Path file, String suffix) {
        return file.resolveSibling(file.getFileName() + suffix);
    }

    /** @return the settings, null when the file can't be loaded (reported) */
    private Properties load(Path file, String content) throws IOException {
        Properties settings = new Properties();
        try {
            settings.load(new StringReader(content));
            return settings;
        } catch (IllegalArgumentException e) {
            add(Level.FAIL, file, "can't be loaded: " + e.getMessage() + " (write \\\\ for a backslash)", List.of());
            return null;
        }
    }

    /** Reads "name value" lines as ConfigManager does: the name in any case, and a backslash is nothing special. */
    private static Properties directives(String content) {
        Properties directives = new Properties();
        content.lines().map(String::trim).filter(line -> !line.isEmpty() && !line.startsWith("#")).forEach(line -> {
            String[] parts = line.split("\\s+", 2);
            directives.setProperty(parts[0].toLowerCase(Locale.ROOT), parts.length == 2 ? parts[1] : "");
        });
        return directives;
    }

    /** server.1.host and x.type become server.#.host and #.type: the numbers are chosen by the site. */
    private static String pattern(String key) {
        String[] parts = key.split("\\.", -1);
        for (int i = 0; i < parts.length; i++) {
            if (NUMBER.matcher(parts[i]).matches()) {
                parts[i] = "#";
            }
        }
        return String.join(".", parts);
    }

    private static Set<String> patterns(Collection<String> keys) {
        Set<String> patterns = new TreeSet<>();
        keys.forEach(key -> patterns.add(pattern(key)));
        return patterns;
    }

    private static Set<String> find(Pattern pattern, String content) {
        Set<String> keys = new TreeSet<>();
        content.lines().forEach(line -> {
            Matcher matcher = pattern.matcher(line);
            if (matcher.find()) {
                keys.add(matcher.group(1));
            }
        });
        return keys;
    }

    private void settings(Path file, String name) throws IOException {
        Path distFile = withSuffix(file, DIST);
        if (!Files.exists(distFile)) {
            add(Level.NOTE, file, "there is no " + name + DIST + ": it belongs to a plugin of your own, or is no longer used",
                    List.of());
            return;
        }
        String content = read(file);
        String distContent = read(distFile);
        boolean directives = DIRECTIVES.contains(name);
        Properties own = directives ? directives(content) : load(file, content);
        Properties dist = directives ? directives(distContent) : load(distFile, distContent);
        if (own == null || dist == null) {
            return;
        }
        Set<String> ownPatterns = patterns(own.stringPropertyNames());
        // kept as a comment: the site knows the setting and does without
        Set<String> ownCommented = patterns(find(directives ? COMMENTED_DIRECTIVE : COMMENTED, content));

        Set<String> missing = new TreeSet<>();
        Set<String> optional = new TreeSet<>();
        for (String key : new TreeSet<>(dist.stringPropertyNames())) {
            String pattern = pattern(key);
            if (ownPatterns.contains(pattern) || ownCommented.contains(pattern)) {
                continue;
            }
            String value = dist.getProperty(key).trim();
            if (pattern.contains("#") || value.isEmpty()) {
                optional.add(pattern);
            } else {
                missing.add(key + "=" + value);
            }
        }
        for (String pattern : patterns(find(OPTIONAL, distContent))) {
            // one that is active too, such as an example with another value, is in missing already
            if (!ownPatterns.contains(pattern) && !ownCommented.contains(pattern) && !dist.containsKey(pattern)) {
                optional.add(pattern);
            }
        }
        // server.#.x only matters to a site with a server.#
        optional.removeIf(pattern -> {
            int number = pattern.indexOf('#');
            return number >= 0 && ownPatterns.stream().noneMatch(p -> p.startsWith(pattern.substring(0, number + 1)));
        });
        if (!missing.isEmpty()) {
            add(Level.WARN, file, "not set, " + name + DIST + " has", missing);
        }
        if (!optional.isEmpty()) {
            add(Level.NOTE, file, "optional settings you don't have", optional);
        }

        if (!ANY_KEY.contains(name)) {
            Set<String> known = patterns(dist.stringPropertyNames());
            known.addAll(patterns(find(COMMENTED, distContent)));
            Set<String> unknown = new TreeSet<>(ownPatterns);
            // the explanations name some settings in a sentence only
            unknown.removeIf(pattern -> known.contains(pattern) || distContent.contains(pattern));
            if (!unknown.isEmpty()) {
                add(Level.NOTE, file, "not in " + name + DIST + ", so misspelt, no longer used or not documented", unknown);
            }
        }
    }

    /** A text that a .theme does not have comes from the .theme.default, so nothing can be missing. */
    private void theme(Path file, Path themes) throws IOException {
        Path defaultFile = withSuffix(file, ".default");
        if (!Files.exists(defaultFile)) {
            // config/themes/german and the like: translations, which have no .theme.default next to them
            if (hasDefaults(themes.resolve(themes.relativize(file).getName(0)))) {
                add(Level.WARN, file, "is not used, there is no " + defaultFile.getFileName() + " in this version", List.of());
            }
            return;
        }
        Properties own = load(file, read(file));
        Properties defaults = load(defaultFile, read(defaultFile));
        if (own == null || defaults == null) {
            return;
        }
        Set<String> unknown = new TreeSet<>(own.stringPropertyNames());
        unknown.removeAll(defaults.stringPropertyNames());
        if (!unknown.isEmpty()) {
            add(Level.NOTE, file, "not in " + defaultFile.getFileName() + ", so a variant of your own or no longer used", unknown);
        }
    }

    private static boolean hasDefaults(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (Stream<Path> walk = Files.walk(directory, FileVisitOption.FOLLOW_LINKS)) {
            return walk.anyMatch(path -> path.toString().endsWith(THEME + ".default"));
        }
    }

    private void text(Path file, String name) throws IOException {
        Path distFile = withSuffix(file, DIST);
        if (!name.endsWith(DIST) && Files.exists(distFile)
                && !read(file).lines().toList().equals(read(distFile).lines().toList())) {
            add(Level.NOTE, file, "your own text, it replaces all of " + distFile.getFileName(), List.of());
        }
    }

    /**
     * A command can be in any file of its directory. X.conf replaces X.conf.dist as a whole, so a command that only
     * the .dist has does not exist on the site.
     *
     * @param files the .conf and .conf.dist files of one directory, ftp or irc
     */
    private void commands(List<Path> files) throws IOException {
        Map<String, Path> defined = new TreeMap<>();
        Map<Path, Path> replaced = new TreeMap<>();
        for (Path file : files) {
            Path own = own(file);
            if (!own.equals(file) && files.contains(own)) {
                replaced.put(own, file);
                continue;
            }
            for (String command : commandNames(file)) {
                Path other = defined.putIfAbsent(command, file);
                if (other != null) {
                    add(Level.FAIL, own.equals(file) ? file : other, "the master can't load a command twice, it is also in "
                            + (own.equals(file) ? other : file).getFileName(), List.of(command));
                }
            }
        }
        for (Map.Entry<Path, Path> entry : replaced.entrySet()) {
            Set<String> missing = new TreeSet<>(commandNames(entry.getValue()));
            missing.removeAll(defined.keySet());
            // "#SITE DOCTOR {" is left out on purpose
            read(entry.getKey()).lines().map(String::trim).filter(line -> line.startsWith("#") && line.endsWith("{"))
                    .forEach(line -> missing.remove(commandName(line.replaceFirst("^#+\\s*", ""))));
            if (!missing.isEmpty()) {
                add(Level.WARN, entry.getKey(), "commands that only " + entry.getValue().getFileName() + " has", missing);
            }
        }
    }

    private static Path own(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(DIST) ? file.resolveSibling(name.substring(0, name.length() - DIST.length())) : file;
    }

    private static String commandName(String header) {
        return header.substring(0, header.length() - 1).trim().toLowerCase(Locale.ROOT);
    }

    /** The names as GlobalContext.loadCommandConfig reads them. What it refuses is reported. */
    private List<String> commandNames(Path file) throws IOException {
        List<String> names = new ArrayList<>();
        boolean inside = false;
        int number = 0;
        for (String raw : read(file).lines().toList()) {
            number++;
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (inside) {
                inside = !line.equals("}");
                if (inside && line.indexOf(' ') == -1) {
                    add(Level.FAIL, file, "can't be loaded: line " + number + " has no value, or the } before it is missing",
                            List.of());
                    return names;
                }
            } else if (line.endsWith("{") && !line.startsWith("skip")) {
                names.add(commandName(line));
                inside = true;
            } else if (!line.startsWith("skip")) {
                add(Level.FAIL, file, "can't be loaded: line " + number + " should end with {", List.of());
                return names;
            }
        }
        if (inside) {
            add(Level.FAIL, file, "can't be loaded: the last command has no }", List.of());
        }
        return names;
    }

    /**
     * drftpd-config-check [config directory]. Exits with 0 when there is nothing to do, 1 when there is, 2 when the
     * check could not run.
     */
    public static void main(String[] args) {
        System.exit(main(args, System.out, System.err));
    }

    static int main(String[] args, PrintStream out, PrintStream err) {
        if (args.length > 1 || args.length == 1 && args[0].startsWith("-")) {
            err.println("usage: drftpd-config-check [config directory]");
            return 2;
        }
        Path config = Path.of(args.length == 1 ? args[0] : ConfigLoader.configPath("config"));
        List<Finding> findings;
        try {
            findings = run(config);
        } catch (IOException e) {
            err.println("can't read " + config + ": " + e);
            return 2;
        }
        out.println("Your files in " + config + " compared with those of the installed version. Nothing is changed.");
        int problems = 0;
        for (Finding finding : findings) {
            out.println();
            out.printf("%-4s %s: %s%s%n", finding.level(), finding.file(), finding.message(), finding.items().isEmpty() ? "" : ":");
            finding.items().forEach(item -> out.println("       " + item));
            problems += finding.level() == Level.NOTE ? 0 : 1;
        }
        out.println();
        out.println(problems == 0 ? "Nothing is missing." : problems + " to look at, see UPGRADING.txt.");
        return problems == 0 ? 0 : 1;
    }
}
