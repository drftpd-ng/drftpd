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
package org.drftpd.rulescheck.master;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.sections.def.SectionManager;
import org.drftpd.master.util.ReplacerUtils;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.drftpd.rulescheck.master.rules.RuleAction;
import org.drftpd.rulescheck.master.rules.RuleFileException;
import org.drftpd.rulescheck.master.rules.RuleLimits;
import org.drftpd.rulescheck.master.rules.RuleSetLoader;
import org.drftpd.zipscript.master.RaceNameMasker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RulesCheckManagerTest {

    private static final String RULES = """
            name=tv
            version=1
            bind.1=/TV/*
            anchor=episode
            exempt.groups=TRUSTED
            vocab.source=WEB
            rule.1.id=I
            rule.1.check=name.required
            rule.1.classes=source
            rule.1.message=Source is required
            rule.2.id=W
            rule.2.check=name.group
            rule.2.action=warn
            rule.2.message=Group is required
            """;

    /** Installs a global context with the default section manager, as on a real site */
    private static class TestContext extends GlobalContext {
        TestContext() {
            _gctx = this;
            _sectionManager = new SectionManager();
        }

        static void reset() {
            _gctx = null;
        }
    }

    @TempDir
    Path dir;

    private final RulesCheckManager _manager = new RulesCheckManager();

    @BeforeEach
    void setUp() throws Exception {
        new TestContext();
        load(RULES, "warn");
    }

    @AfterEach
    void tearDown() {
        TestContext.reset();
    }

    private void load(String rules, String maxAction) throws Exception {
        Path file = Files.writeString(dir.resolve("tv.rules"), rules);
        Properties cfg = new Properties();
        cfg.setProperty("enabled", "true");
        cfg.setProperty("ruleset.1", "tv.rules");
        cfg.setProperty("actions.max", maxAction);
        _manager.load(RulesCheckSettings.read(cfg),
                name -> RuleSetLoader.load(file, name, RuleLimits.DEFAULT));
    }

    @Test
    void statusOfAName() throws Exception {
        assertEquals(StageResult.PASS, _manager.checkName("/TV/Show.S01E01.WEB-GRP").getStatus());
        assertEquals(StageResult.SKIPPED, _manager.checkName("/TV/Show-TRUSTED").getStatus());
        assertNull(_manager.checkName("/MP3/Artist-Album-GRP"));

        StageResult failed = _manager.checkName("/TV/Show.S01E01");
        assertEquals(StageResult.FAIL, failed.getStatus());
        assertEquals("tv", failed.getRuleSet());
        assertEquals("1", failed.getVersion());
        assertEquals("Show.S01E01", failed.getCheckedName());
        assertEquals(List.of("I [info] Source is required (missing: source)",
                        "W [warn] Group is required (no -GROUP at the end)"),
                failed.getViolations().stream().map(Object::toString).toList());
    }

    @Test
    void unknownIsNotAFailure() throws Exception {
        load("name=t\nversion=1\nbind.1=/TV/*\nanchor=episode\nrule.1.id=U\nrule.1.check=name.unknown\n", "warn");
        StageResult result = _manager.checkName("/TV/Not.An.Episode-GRP");
        assertEquals(StageResult.UNKNOWN, result.getStatus());
        assertEquals(List.of("U"), result.getUnknownRules());
    }

    @Test
    void onlyWarningsAreAddedToTheReply() throws Exception {
        CommandResponse response = new CommandResponse(257, "created");
        RulesCheckHooks.addWarnings(_manager.checkName("/TV/Show.S01E01"), response);
        assertEquals(List.of("Rules tv/1 W [warn] Group is required (no -GROUP at the end)"),
                List.copyOf(response.getComment()));
    }

    @Test
    void actionsMaxInfoSilencesWarnings() throws Exception {
        load(RULES, "info");
        StageResult result = _manager.checkName("/TV/Show.S01E01");
        assertTrue(result.getViolations().stream().allMatch(v -> v.getAction().equals("info")));
        CommandResponse response = new CommandResponse(257, "created");
        RulesCheckHooks.addWarnings(result, response);
        assertEquals(0, response.getComment().size());
    }

    @Test
    void controlCharactersOfTheNameAreNotRepeated() throws Exception {
        StageResult result = _manager.checkName("/TV/Show.S01E01.WEB-A\u0003\u0002B");
        assertEquals(StageResult.PASS, result.getStatus());
        load(RULES + "rule.2.pattern=^[A-Z]+$\n", "warn");
        assertEquals("group: A??B",
                _manager.checkName("/TV/Show.S01E01.WEB-A\u0003\u0002B").getViolations().getFirst().getDetail());
        assertEquals(203, RulesCheckManager.clean("x".repeat(500)).length());
    }

    @Test
    void releaseDirectories() {
        assertTrue(RulesCheckManager.isRelease(new DirectoryHandle("/TV/Show.S01E01-GRP")));
        assertFalse(RulesCheckManager.isRelease(new DirectoryHandle("/TV/Show.S01E01-GRP/Sample")));
        assertFalse(RulesCheckManager.isRelease(new DirectoryHandle("/TV/[NUKED]-Show.S01E01-GRP")));
        assertFalse(RulesCheckManager.isRelease(new DirectoryHandle("/TV")));
        assertFalse(RulesCheckManager.isRelease(new DirectoryHandle("/")));
    }

    @Test
    void settingsFallBackToDefaults() {
        Properties cfg = new Properties();
        RulesCheckSettings settings = RulesCheckSettings.read(cfg);
        assertFalse(settings.enabled());
        assertEquals(RuleAction.WARN, settings.maxAction());
        assertEquals(RuleLimits.DEFAULT, settings.limits());

        cfg.setProperty("ruleset.10", "ten.rules");
        cfg.setProperty("ruleset.2", "two.rules");
        cfg.setProperty("ruleset.3", "../../perms.rules");
        cfg.setProperty("ruleset.4", "two.rules");
        cfg.setProperty("ruleset.5", "notes.txt");
        cfg.setProperty("ruleset.01", "one.rules");
        cfg.setProperty("actions.max", "nukes");
        cfg.setProperty("limits.rules", "-1");
        cfg.setProperty("limits.regex.millis", "x");
        settings = RulesCheckSettings.read(cfg);
        assertEquals(List.of("two.rules", "ruleset.3=../../perms.rules", "ruleset.5=notes.txt", "ten.rules",
                "ruleset.01"), settings.files());
        assertEquals(Set.of("ruleset.3=../../perms.rules", "ruleset.5=notes.txt", "ruleset.01"),
                settings.invalid().keySet());
        assertEquals(RuleAction.WARN, settings.maxAction());
        assertEquals(RuleLimits.DEFAULT, settings.limits());

        cfg.setProperty("actions.max", "Nuke");
        assertEquals(RuleAction.NUKE, RulesCheckSettings.read(cfg).maxAction());
    }

    @Test
    void anInvalidLineIsARejectedRuleSet() throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("ruleset.1", "../tv.rules");
        List<String> asked = new ArrayList<>();
        _manager.load(RulesCheckSettings.read(cfg), name -> {
            asked.add(name);
            throw new RuleFileException(name, 0, "test");
        });
        assertEquals(List.of(), asked, "the file is never opened");
        assertEquals(List.of("ruleset.1=../tv.rules: DISABLED - ruleset.1=../tv.rules: expected the name of a .rules"
                        + " file in config/plugins/rulescheck", "The rules check is off (enabled=false in"
                        + " rulescheck.conf)"), comments(RulesCheckCommands.status(_manager)));
    }

    @Test
    void shippedConfigIsOffAndHasTheDefaults() throws Exception {
        Properties cfg = resource("/master/config/plugins/rulescheck.conf.dist");
        assertEquals(RulesCheckSettings.read(new Properties()), RulesCheckSettings.read(cfg));
    }

    private static Properties resource(String name) throws Exception {
        Properties p = new Properties();
        try (InputStream in = RulesCheckManagerTest.class.getResourceAsStream(name)) {
            assertNotNull(in, name);
            p.load(in);
        }
        return p;
    }

    @Test
    void commandOutput() throws Exception {
        assertEquals(List.of("Rule set tv, version 1", "I [info] name.required: Source is required",
                "W [warn] name.group: Group is required"), comments(RulesCheckCommands.rules(_manager, "/TV")));
        assertEquals("No rule set applies to /MP3", RulesCheckCommands.rules(_manager, "/MP3").getMessage());
        assertEquals(List.of("tv.rules: tv, version 1, 2 rules"), comments(RulesCheckCommands.status(_manager)));
        assertEquals(List.of("/TV/Show.S01E01-G", "Rule set tv, version 1: name fail",
                        "I [info] Source is required (missing: source)"),
                comments(RulesCheckCommands.checkOnly(_manager, "/TV/Show.S01E01-G")));

        load("name=tv\n", "warn");
        assertEquals(List.of("tv.rules: tv, version 1, 2 rules, NEWER FILE REJECTED - tv.rules: version is missing"),
                comments(RulesCheckCommands.status(_manager)));
    }

    private static List<String> comments(CommandResponse response) {
        assertEquals(200, response.getCode());
        return List.copyOf(response.getComment());
    }

    @Test
    void resolvesPaths() {
        DirectoryHandle tv = new DirectoryHandle("/TV");
        assertEquals("/TV", RulesCheckCommands.resolve(tv, ""));
        assertEquals("/TV/HD", RulesCheckCommands.resolve(tv, "HD/"));
        assertEquals("/MP3", RulesCheckCommands.resolve(tv, "/MP3"));
        assertEquals("/MP3", RulesCheckCommands.resolve(tv, "../../.././MP3"));
        assertEquals("/", RulesCheckCommands.resolve(new DirectoryHandle("/"), ""));
    }

    @Test
    void announceVariables() throws Exception {
        StageResult result = _manager.checkName("/TV/Show.S01E01");
        Map<String, Object> env = new HashMap<>();
        RulesCheckAnnouncer.fillResult(env, result, 3);
        assertEquals("I, W", env.get("ruleid"));
        assertEquals("Source is required (missing: source); Group is required (no -GROUP at the end)",
                env.get("message"));
        assertEquals("warn", env.get("action"));
        assertEquals(RulesCheckAnnouncer.KEY_WARN, RulesCheckAnnouncer.themeKey(result));

        RulesCheckAnnouncer.fillResult(env, result, 1);
        assertEquals("I +1 more", env.get("ruleid"));
        assertEquals("warn", env.get("action"), "also when the warning is not one of the rules shown");

        load(RULES, "info");
        assertEquals(RulesCheckAnnouncer.KEY_INFO, RulesCheckAnnouncer.themeKey(_manager.checkName("/TV/Show")));

        env.clear();
        env.put("bold", "${b}");
        RulesCheckAnnouncer.fillResult(env, _manager.checkName("/TV/Show.${path}"), 3);
        RulesCheckAnnouncer.fillPath(env, "/TV/${user}$${ruleid}", "TV", "${bold}");
        RulesCheckAnnouncer.fillUser(env, "${action}", "$", new RaceNameMasker(new Properties()), "TV");
        assertEquals("/TV/${user}$${ruleid} ${bold} ${action} $ I, W",
                ReplacerUtils.jprintf("${path} ${sectioncolor} ${user} ${group} ${ruleid}", env));
        assertEquals("a ${message} b", ReplacerUtils.jprintf("a ${x} b",
                Map.of("x", RulesCheckAnnouncer.escape("${message}"))));

        Properties hide = new Properties();
        hide.setProperty("hideuser.enabled", "true");
        hide.setProperty("hideuser.users", "bob");
        RulesCheckAnnouncer.fillUser(env, "bob", "grp", new RaceNameMasker(hide), "TV");
        assertEquals("Anonymous", env.get("user"));
        assertEquals("Anonymous", env.get("group"));

        Properties theme = resource("/master/config/themes/irc/rulescheck.announcer.theme.default");
        assertTrue(theme.containsKey(RulesCheckAnnouncer.KEY_INFO));
        assertTrue(theme.containsKey(RulesCheckAnnouncer.KEY_WARN));
    }
}
