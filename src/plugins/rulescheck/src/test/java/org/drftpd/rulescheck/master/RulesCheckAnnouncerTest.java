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

import org.drftpd.master.sitebot.AnnounceWriter;
import org.drftpd.master.sitebot.NullOutputWriter;
import org.drftpd.master.sitebot.OutputWriter;
import org.drftpd.master.sitebot.SiteBot;
import org.drftpd.master.sitebot.config.AnnounceConfig;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.rulescheck.master.metadata.RuleViolation;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Where results are announced, for different settings in irc.announce.conf.
 */
class RulesCheckAnnouncerTest {

    private static final String DEFAULT = """
            default.section.1=*
            default.section.1.destination=#main
            default.destination=#main
            """;

    @TempDir
    Path dir;

    private TestSite _site;
    private DirectoryHandle _release;

    @BeforeEach
    void setUp() throws Exception {
        _site = new TestSite(dir);
        _release = TestSite.mkdir("/TV/Bad");
    }

    @AfterEach
    void tearDown() {
        _site.close();
    }

    private static class Channel extends OutputWriter {
        private final String _name;

        Channel(String name) {
            _name = name;
        }

        @Override
        public String toString() {
            return _name;
        }
    }

    /** @return the destinations of a result with this action: channels, "null" for off, "none" without any line */
    private String destination(String action, String settings) throws Exception {
        SiteBot bot = new SiteBot("");
        for (String name : List.of("#main", "#rules", "#nukes")) {
            bot.getWriters().put(name, new Channel(name));
        }
        Properties cfg = new Properties();
        cfg.load(new StringReader(settings));
        List<String> types = new ArrayList<>(List.of(new RulesCheckAnnouncer().getEventTypes()));
        types.add("default");
        AnnounceConfig config = new AnnounceConfig(new ArrayList<>(types), bot, cfg) {
        };
        StageResult result = new StageResult("tv", "1", "Bad", 1, StageResult.FAIL,
                List.of(new RuleViolation("I", "info", "", ""), new RuleViolation("N", action, "", "")), List.of());
        AnnounceWriter writer = RulesCheckAnnouncer.writer(config, result, _release);
        if (writer == null) {
            return "none";
        }
        return String.join(" ", writer.getOutputWriters().stream()
                .map(w -> w instanceof NullOutputWriter ? "null" : w.toString()).toList());
    }

    private void assertDestinations(String warn, String nuke, String settings) throws Exception {
        assertEquals(warn, destination("warn", settings));
        assertEquals(nuke, destination("nuke", settings));
    }

    @Test
    void withoutLinesOfTheirOwn() throws Exception {
        assertDestinations("#main", "#main", DEFAULT);
        assertDestinations("none", "none", "");
    }

    @Test
    void rulesFailIsOff() throws Exception {
        assertDestinations("null", "null", DEFAULT + """
                rules.fail.section.1=*
                rules.fail.section.1.destination=null
                """);
        assertDestinations("null", "null", DEFAULT + """
                rules.fail.path.1=/TV/*
                rules.fail.path.1.destination=null
                """);
    }

    @Test
    void rulesFailHasAChannel() throws Exception {
        assertDestinations("#rules", "#rules", DEFAULT + """
                rules.fail.section.1=*
                rules.fail.section.1.destination=#rules
                """);
    }

    @Test
    void rulesNukeHasAChannel() throws Exception {
        for (String fail : List.of("#rules", "null")) {
            assertDestinations(fail, "#nukes", DEFAULT + """
                    rules.fail.section.1=*
                    rules.fail.section.1.destination=%s
                    rules.nuke.section.1=*
                    rules.nuke.section.1.destination=#nukes
                    """.formatted(fail));
        }
        assertDestinations("#main", "#nukes", DEFAULT + """
                rules.nuke.path.1=/TV/*
                rules.nuke.path.1.destination=#nukes
                """);
        assertDestinations("none", "#nukes", """
                rules.nuke.section.1=TV
                rules.nuke.section.1.destination=#nukes
                """);
    }

    @Test
    void onlyRulesNukeIsOff() throws Exception {
        assertDestinations("#rules", "null", DEFAULT + """
                rules.fail.section.1=*
                rules.fail.section.1.destination=#rules
                rules.nuke.section.1=*
                rules.nuke.section.1.destination=null
                """);
    }

    /** A line for another place says nothing about this one */
    @Test
    void rulesNukeForAnotherSection() throws Exception {
        assertDestinations("#rules", "#rules", DEFAULT + """
                rules.fail.section.1=*
                rules.fail.section.1.destination=#rules
                rules.nuke.section.1=MP3
                rules.nuke.section.1.destination=#nukes
                rules.nuke.path.1=/MP3/*
                rules.nuke.path.1.destination=#nukes
                """);
    }
}
