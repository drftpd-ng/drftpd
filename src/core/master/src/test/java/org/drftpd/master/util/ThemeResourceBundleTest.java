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
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

public class ThemeResourceBundleTest {

    @TempDir
    Path dir;

    private void write(String name, String content) throws IOException {
        Files.write(dir.resolve(name), content.getBytes(StandardCharsets.UTF_8));
    }

    /** themes/ftp with one file, themes/german/ftp with a translation. */
    private String themesWithGerman() throws IOException {
        Files.createDirectories(dir.resolve("ftp"));
        Files.createDirectories(dir.resolve("german/ftp"));
        write("ftp/a.theme.default", "one=default one\ntwo=default two\nthree=default three\n");
        write("german/ftp/a.theme", "one=german one\ntwo=german two\n");
        return dir.resolve("ftp").toString();
    }

    @Test
    public void languageGoesBetweenTheSiteAndTheDefault() throws IOException {
        String themes = themesWithGerman();
        write("ftp/a.theme", "one=site one\n");
        ThemeResourceBundle bundle = new ThemeResourceBundle(themes, " German ");

        assertEquals("site one", bundle.getString("one"));
        assertEquals("german two", bundle.getString("two"));
        assertEquals("default three", bundle.getString("three"));
        assertEquals(3, java.util.Collections.list(bundle.getKeys()).size());
    }

    @Test
    public void languageWorksWithoutAThemeOfTheSite() throws IOException {
        ThemeResourceBundle bundle = new ThemeResourceBundle(themesWithGerman(), "german");

        assertEquals("german one", bundle.getString("one"));
        assertEquals("default three", bundle.getString("three"));
    }

    @Test
    public void englishAndUnknownLanguagesUseTheDefaultTexts() throws IOException {
        String themes = themesWithGerman();
        for (String language : new String[]{null, "", " ", "english", "klingon", "../german", "german/ftp", "."}) {
            assertEquals("default one", new ThemeResourceBundle(themes, language).getString("one"), "" + language);
        }
    }

    @Test
    public void overrideOnlyKeysAreVisible() throws IOException {
        write("a.theme.default", "plain=default plain\nkept=default kept\n");
        write("a.theme", "plain=override plain\nplain.rar=override variant\n");
        ThemeResourceBundle bundle = new ThemeResourceBundle(dir.toString());

        assertTrue(bundle.containsKey("plain.rar"));
        assertEquals("override variant", bundle.getString("plain.rar"));
        assertEquals("override plain", bundle.getString("plain"));
        assertEquals("default kept", bundle.getString("kept"));
    }

    @Test
    public void overrideOfExistingKeysOnlyIsUnchanged() throws IOException {
        // characterization: same results as before the override keys were listed
        write("a.theme.default", "one=default one\ntwo=default two\n");
        write("a.theme", "one=override one\n");
        ThemeResourceBundle bundle = new ThemeResourceBundle(dir.toString());

        assertEquals("override one", bundle.getString("one"));
        assertFalse(bundle.containsKey("three"));
        assertEquals(2, java.util.Collections.list(bundle.getKeys()).size());
    }

    @Test
    public void overrideCopyFallsBackToDefaultForKeysItLacks() throws IOException {
        // fixed behaviour: the old code listed the key but returned nothing for it
        write("a.theme.default", "one=default one\ntwo=default two\n");
        write("a.theme", "one=override one\n");
        ThemeResourceBundle bundle = new ThemeResourceBundle(dir.toString());

        assertEquals("default two", bundle.getString("two"));
    }

    @Test
    public void defaultOnlyKeysStillWork() throws IOException {
        write("a.theme.default", "plain=default plain\nplain.zip=default variant\n");
        ThemeResourceBundle bundle = new ThemeResourceBundle(dir.toString());

        assertEquals("default variant", bundle.getString("plain.zip"));
        assertFalse(bundle.containsKey("plain.rar"));
    }
}
