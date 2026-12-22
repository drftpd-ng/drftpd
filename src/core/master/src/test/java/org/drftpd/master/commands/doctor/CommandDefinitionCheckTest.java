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
package org.drftpd.master.commands.doctor;

import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class CommandDefinitionCheckTest {

    static boolean instantiated;

    public static class GoodCommand extends CommandInterface {
        public GoodCommand() {
            instantiated = true;
        }

        public CommandResponse doIt(CommandRequest request) {
            return null;
        }
    }

    public static class NoConstructor extends CommandInterface {
        public NoConstructor(String argument) {
        }

        public CommandResponse doIt(CommandRequest request) {
            return null;
        }
    }

    public static class NotACommand {
        public CommandResponse doIt(CommandRequest request) {
            return null;
        }
    }

    private static final String PACKAGE = "org.drftpd.master.commands.doctor";

    @TempDir
    Path dir;

    @BeforeAll
    static void requireNoConfigPathOverride() {
        Assumptions.assumeTrue(System.getenv("DRFTPD_CONFIG_PATH") == null);
    }

    private static String definition(String name, String clazz, String method) {
        return name + " {\nplugin " + PACKAGE + "\nclass CommandDefinitionCheckTest$" + clazz + "\nmethod " + method
                + "\nperms *\n}\n";
    }

    private List<CheckResult> run(String text) throws IOException {
        Files.writeString(dir.resolve("core.conf"), text);
        return CommandDefinitionCheck.run(dir.toString(), null, null);
    }

    private static void assertOneFail(List<CheckResult> results, String... parts) {
        assertEquals(1, results.size(), results.toString());
        assertEquals(CheckResult.Level.FAIL, results.get(0).level());
        for (String part : parts) {
            assertTrue(results.get(0).message().contains(part), results.toString());
        }
    }

    @Test
    public void validDefinitionsGiveOneLineAndAreNotInstantiated() throws IOException {
        instantiated = false;
        List<CheckResult> results = run(definition("ONE", "GoodCommand", "doIt")
                + definition("TWO", "GoodCommand", "doIt"));
        assertEquals(1, results.size(), results.toString());
        assertEquals(CheckResult.Level.OK, results.get(0).level());
        assertTrue(results.get(0).message().startsWith("2 definitions"));
        assertFalse(instantiated);
    }

    @Test
    public void eachBrokenDefinitionIsNamed() throws IOException {
        assertOneFail(run(definition("ONE", "GoodCommand", "doIt") + definition("TWO", "Missing", "doIt")),
                "'two'", "not found");
        assertOneFail(run(definition("ONE", "GoodCommand", "doOther")), "'one'", "method doOther");
        assertOneFail(run(definition("ONE", "NoConstructor", "doIt")), "public constructor");
        assertOneFail(run(definition("ONE", "NotACommand", "doIt")), "not a command class");
        assertOneFail(run("ONE {\nplugin x\nclass y\nmethod z\n}\n"), "no 'perms' line");
    }

    @Test
    public void anUnreadableFileIsAFail() throws IOException {
        assertOneFail(run(definition("ONE", "GoodCommand", "doIt") + definition("ONE", "GoodCommand", "doIt")),
                "one is already mapped");
        assertOneFail(run("ONE {\nplugin x\n"), "Premature end of file");
        assertOneFail(CommandDefinitionCheck.run(dir.resolve("none").toString(), null, null), "does not exist");
    }

    @Test
    public void aCommandThatFailedToStartIsReported() throws IOException {
        Files.writeString(dir.resolve("core.conf"), definition("ONE", "GoodCommand", "doIt"));
        Properties one = new Properties();
        one.put("plugin", PACKAGE);
        one.put("class", "CommandDefinitionCheckTest$GoodCommand");
        one.put("method", "doIt");
        one.put("perms", "*");
        assertOneFail(CommandDefinitionCheck.run(dir.toString(), Map.of("one", one), Set.of()), "'one'", "log");
        assertEquals(CheckResult.Level.OK,
                CommandDefinitionCheck.run(dir.toString(), Map.of("one", one), Set.of("one")).get(0).level());
        // added or changed on disk since: the last load says nothing about it
        assertEquals(CheckResult.Level.OK,
                CommandDefinitionCheck.run(dir.toString(), Map.of(), Set.of()).get(0).level());
    }

    @Test
    public void theShippedDefinitionsAreValid() {
        for (String frontend : List.of("ftp", "irc")) {
            List<CheckResult> results = CommandDefinitionCheck.run(
                    Path.of("src/main/resources/master/config/commands", frontend).toAbsolutePath().toString(), null, null);
            for (CheckResult result : results) {
                // core.conf also defines commands of the trial and links plugins, which this module can't see
                assertTrue(result.level() == CheckResult.Level.OK
                        || result.message().matches(".* class org\\.drftpd\\.(trial|links)\\..* not found"), result.toString());
            }
        }
    }
}
