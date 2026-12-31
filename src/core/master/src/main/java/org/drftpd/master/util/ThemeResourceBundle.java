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

import org.apache.commons.collections4.IteratorUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.drftpd.common.util.ConfigLoader.configPath;

class ThemeBundle {
    private final Path path;
    private final ExtendedPropertyResourceBundle bundle;

    public ThemeBundle(Path path, ExtendedPropertyResourceBundle bundle) {
        this.path = path;
        this.bundle = bundle;
    }

    public Path getPath() {
        return path;
    }

    public ExtendedPropertyResourceBundle getBundle() {
        return bundle;
    }
}

public class ThemeResourceBundle extends ResourceBundle {
    private static final Logger logger = LogManager.getLogger(ThemeResourceBundle.class);
    /** The language of the .theme.default files. */
    private static final String DEFAULT_LANGUAGE = "english";

    private final String _confDirectory;
    private final String _language;
    private final Map<String, ThemeBundle> combined = new HashMap<>();

    public ThemeResourceBundle(String confDirectory) {
        this(confDirectory, DEFAULT_LANGUAGE);
    }

    /**
     * @param confDirectory the directory with the .theme.default and .theme files, such as config/themes/ftp
     * @param language      a directory next to it, such as german for config/themes/german/ftp. Its .theme files
     *                      are used for the keys that the .theme files of the site don't have. English, null or an
     *                      empty name for the .theme.default files alone.
     */
    public ThemeResourceBundle(String confDirectory, String language) {
        _confDirectory = confDirectory;
        _language = language == null || language.isBlank() ? DEFAULT_LANGUAGE : language.trim().toLowerCase(Locale.ROOT);
        loadProperties();
    }

    /**
     * @return the directory with the texts of the language, null for English or when there is none
     */
    private Path languageDirectory(Path themes) {
        if (_language.equals(DEFAULT_LANGUAGE)) {
            return null;
        }
        // A name, not a path
        if (_language.matches("[a-z0-9_-]+")) {
            Path directory = themes.toAbsolutePath().resolveSibling(_language).resolve(themes.getFileName());
            if (Files.isDirectory(directory)) {
                return directory;
            }
        }
        logger.error("theme.language={}: there are no texts in this language for {}, English is used", _language, themes);
        return null;
    }

    private static ExtendedPropertyResourceBundle load(Path file, ExtendedPropertyResourceBundle parent) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            ExtendedPropertyResourceBundle bundle = new ExtendedPropertyResourceBundle(in);
            if (parent != null) {
                bundle.setParent(parent);
            }
            return bundle;
        }
    }

    private void loadProperties() {
        try {
            String configurationPath = configPath(_confDirectory);
            Path targetPath = new File(configurationPath).toPath();
            List<Path> themeFiles;
            try (Stream<Path> pathStream = Files.walk(targetPath)) {
                themeFiles = pathStream.filter(f -> f.getFileName().toString().endsWith(".theme.default"))
                        .collect(Collectors.toList());
            }
            Path languageDirectory = languageDirectory(targetPath);
            for (Path themeFile : themeFiles) {
                String overrideName = themeFile.getFileName().toString().replace(".default", "");
                // A key is looked up in the .theme of the site, then in the language, then in the .theme.default
                ExtendedPropertyResourceBundle bundle = load(themeFile, null);
                if (languageDirectory != null) {
                    Path translation = languageDirectory.resolve(targetPath.relativize(themeFile)).resolveSibling(overrideName);
                    if (Files.exists(translation)) {
                        bundle = load(translation, bundle);
                    }
                }
                Path override = themeFile.resolveSibling(overrideName);
                if (Files.exists(override)) {
                    bundle = load(override, bundle);
                }
                // getKeys has the keys of the parents too. An override can define keys the .default does not
                // have (e.g. per-type variants)
                combineBundles(themeFile, bundle, IteratorUtils.toList(bundle.getKeys().asIterator()));
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private void combineBundles(Path themeFile, ExtendedPropertyResourceBundle bundle, List<String> keys) {
        for (String key : keys) {
            ThemeBundle existBundle = combined.get(key);
            if (existBundle != null) {
                logger.error("Theme key collision for key {} [{} and {}]", key, existBundle.getPath().toString(), themeFile.toString());
            }
            combined.put(key, new ThemeBundle(themeFile, bundle));
        }
    }

    @Override
    public Object handleGetObject(String key) {
        if (key == null) {
            throw new NullPointerException();
        }
        ThemeBundle bundle = combined.get(key);
        if (bundle == null) {
            logger.error("No theme file available for key {}", key);
            return "No theme available";
        }
        // getObject, not handleGetObject: an override copy has to fall back to its .default parent
        return bundle.getBundle().getObject(key);
    }

    @Override
    public Enumeration<String> getKeys() {
        return Collections.enumeration(combined.keySet());
    }
}