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

import org.drftpd.common.util.ConfigUpgradeCheck.Finding;
import org.drftpd.common.util.ConfigUpgradeCheck.Level;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ConfigUpgradeCheckTest {

    @TempDir
    Path _config;

    private void write(String file, String... lines) throws IOException {
        Path path = _config.resolve(file);
        Files.createDirectories(path.getParent());
        Files.write(path, List.of(lines));
    }

    private List<Finding> run() throws IOException {
        return ConfigUpgradeCheck.run(_config);
    }

    /** The only finding, which must be of this level and file. */
    private List<String> only(Level level, String file) throws IOException {
        List<Finding> findings = run();
        assertEquals(1, findings.size(), findings.toString());
        assertEquals(level, findings.get(0).level(), findings.toString());
        assertEquals(file, findings.get(0).file());
        return findings.get(0).items();
    }

    private static String[] command(String name) {
        return new String[]{name + " {", "plugin org.example", "class Example", "method do", "perms *", "}"};
    }

    private static String[] commands(String... names) {
        return Stream.of(names).flatMap(name -> Stream.of(command(name))).toArray(String[]::new);
    }

    @Test
    public void filesOfTheVersionAloneAreFine() throws IOException {
        write("master.conf.dist", "master.bindport=1099");
        write("commands/ftp/core.conf.dist", commands("SITE HELP"));
        assertEquals(List.of(), run());
    }

    @Test
    public void missingSettings() throws IOException {
        write("master.conf.dist", "master.bindport=1099", "theme.language=english", "empty=", "#ssl.client_auth=want");
        write("master.conf", "master.bindport=2000");
        List<Finding> findings = run();
        assertEquals(List.of(Level.WARN, Level.NOTE), findings.stream().map(Finding::level).toList());
        assertEquals(List.of("theme.language=english"), findings.get(0).items());
        assertEquals(List.of("empty", "ssl.client_auth"), findings.get(1).items());
    }

    @Test
    public void aSettingKeptAsACommentIsLeftOutOnPurpose() throws IOException {
        write("master.conf.dist", "theme.language=english", "#ssl.client_auth=want");
        write("master.conf", "# theme.language=german", "#ssl.client_auth=need");
        assertEquals(List.of(), run());
    }

    @Test
    public void anExampleOfAMissingSettingIsNotOptionalToo() throws IOException {
        write("plugins/imdb.conf.dist", "#search.enabled=true", "search.enabled=false");
        write("plugins/imdb.conf", "");
        assertEquals(List.of("search.enabled=false"), only(Level.WARN, "plugins/imdb.conf"));
    }

    @Test
    public void numbersAreChosenByTheSite() throws IOException {
        write("plugins/irc.conf.dist", "server.1.host=irc.example.net", "server.1.use_ssl=true", "channel.1=#drftpd",
                "channel.1.perms=*", "#server.1.ssl.verify=false");
        write("plugins/irc.conf", "server.7.host=a", "server.8.host=b");
        // one line for both servers, nothing about the channels of a site without any
        assertEquals(List.of("server.#.ssl.verify", "server.#.use_ssl"), only(Level.NOTE, "plugins/irc.conf"));
    }

    @Test
    public void unknownSettingsAreNamedWithoutTheirValue() throws IOException {
        write("plugins/archive.conf.dist", "# x.type = (Required) - The type", "# The old name, cycle.minutes, still works");
        write("plugins/archive.conf", "1.type=A", "cycle.minutes=5", "1.tpye=secret");
        assertEquals(List.of("#.tpye"), only(Level.NOTE, "plugins/archive.conf"));
        assertFalse(run().toString().contains("secret"));
    }

    @Test
    public void linesWithoutAnEqualsSign() throws IOException {
        write("perms.conf.dist", "upload         *   *", "renameown      *   *");
        write("perms.conf", "upload /a/* =siteop", "upload * *");
        assertEquals(List.of("renameown=*   *"), only(Level.WARN, "perms.conf"));
    }

    @Test
    public void directivesAreReadAsTheMasterDoes() throws IOException {
        write("perms.conf.dist", "upload         *   *", "renameown      *   *");
        // no escapes, and the name in any case
        write("perms.conf", "Upload /a\\users/* *", "#renameown * *");
        assertEquals(List.of(), run());
    }

    @Test
    public void aBackupIsNotChecked() throws IOException {
        write("master.conf.dist", "a=1");
        write("commands.bak/ftp/core.conf", "SITE HELP {", "}");
        write("old/master.conf", "b=2");
        assertEquals(List.of(), run());
    }

    @Test
    public void aLinkedDirectoryIsChecked(@TempDir Path elsewhere) throws IOException {
        write("master.conf.dist", "a=1");
        Files.writeString(elsewhere.resolve("irc.conf.dist"), "a=1\nb=2\n");
        Files.writeString(elsewhere.resolve("irc.conf"), "a=1\n");
        try {
            Files.createSymbolicLink(_config.resolve("plugins"), elsewhere);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }
        assertEquals(List.of("b=2"), only(Level.WARN, "plugins/irc.conf"));
    }

    @Test
    public void aFileThatCannotBeLoaded() throws IOException {
        write("master.conf.dist", "a=1");
        write("master.conf", "a=d:\\users");
        only(Level.FAIL, "master.conf");
    }

    @Test
    public void aFileWithoutDist() throws IOException {
        write("plugins/irc.conf.dist", "a=1");
        write("plugins/mine.conf", "a=1");
        only(Level.NOTE, "plugins/mine.conf");
    }

    @Test
    public void missingCommands() throws IOException {
        write("commands/ftp/core.conf.dist", commands("SITE HELP", "SITE DOCTOR", "SITE RESET", "SITE MOVED"));
        write("commands/ftp/core.conf", commands("site help"));
        // moved to another file, and only known on IRC
        write("commands/ftp/mine.conf", commands("SITE MOVED"));
        write("commands/irc/core.conf.dist", commands("SITE RESET"));
        assertEquals(List.of("site doctor", "site reset"), only(Level.WARN, "commands/ftp/core.conf"));
    }

    @Test
    public void aCommandKeptAsACommentIsLeftOutOnPurpose() throws IOException {
        write("commands/ftp/core.conf.dist", commands("SITE HELP", "SITE DOCTOR"));
        write("commands/ftp/core.conf", Stream.concat(Stream.of(command("SITE HELP")),
                Stream.of("# SITE DOCTOR {", "#class Doctor", "#}")).toArray(String[]::new));
        assertEquals(List.of(), run());
    }

    @Test
    public void aCommandThatMovedIsThereTwice() throws IOException {
        write("commands/ftp/core.conf.dist", commands("SITE HELP"));
        write("commands/ftp/core.conf", commands("SITE HELP", "SITE REQUEST"));
        write("commands/ftp/request.conf.dist", commands("SITE REQUEST"));
        assertEquals(List.of("site request"), only(Level.FAIL, "commands/ftp/core.conf"));
    }

    @Test
    public void commandsThatCannotBeRead() throws IOException {
        write("commands/ftp/core.conf.dist", commands("SITE HELP"));
        write("commands/ftp/core.conf", "SITE HELP", "{");
        List<Finding> findings = run();
        assertEquals(Level.FAIL, findings.get(0).level());
        assertTrue(findings.get(0).message().contains("line 1"), findings.toString());

        write("commands/ftp/core.conf", "SITE HELP {", "class Help");
        only(Level.FAIL, "commands/ftp/core.conf");
        write("commands/ftp/core.conf", "SITE HELP {", "class", "}");
        only(Level.FAIL, "commands/ftp/core.conf");
    }

    @Test
    public void themes() throws IOException {
        write("master.conf.dist", "a=1");
        write("themes/ftp/core.theme.default", "welcome=Hello", "bye=Bye");
        write("themes/ftp/core.theme", "welcome=Hi", "welcome.siteop=Hi boss");
        // a translation has no .theme.default next to it
        write("themes/german/ftp/core.theme", "welcome=Hallo");
        assertEquals(List.of("welcome.siteop"), only(Level.NOTE, "themes/ftp/core.theme"));

        Files.delete(_config.resolve("themes/ftp/core.theme"));
        write("themes/ftp/old.theme", "welcome=Hi");
        only(Level.WARN, "themes/ftp/old.theme");
    }

    @Test
    public void texts() throws IOException {
        write("themes/text/welcome.txt.dist", "Hello");
        write("themes/text/welcome.txt", "Hello");
        assertEquals(List.of(), run());
        write("themes/text/welcome.txt", "Welcome to my site");
        assertEquals(List.of(), only(Level.NOTE, "themes/text/welcome.txt"));
    }

    @Test
    public void withoutTheFilesOfTheVersion() throws IOException {
        write("master.conf", "a=1");
        only(Level.FAIL, "");
        assertThrows(IOException.class, () -> ConfigUpgradeCheck.run(_config.resolve("none")));
    }

    private int main(ByteArrayOutputStream out, String... args) {
        PrintStream stream = new PrintStream(out, true, StandardCharsets.UTF_8);
        return ConfigUpgradeCheck.main(args, stream, stream);
    }

    @Test
    public void theProgram() throws IOException {
        write("master.conf.dist", "a=1", "b=2");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(0, main(out, _config.toString()));
        write("master.conf", "a=1");
        out.reset();
        assertEquals(1, main(out, _config.toString()));
        String text = out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(text.contains("WARN master.conf: not set, master.conf.dist has:\n       b=2\n"), text);
        assertEquals("a=1", Files.readString(_config.resolve("master.conf")).trim());
        assertEquals(2, main(out, _config.resolve("none").toString()));
        assertEquals(2, main(out, "--help"));
        assertEquals(2, main(out, "a", "b"));
    }
}
