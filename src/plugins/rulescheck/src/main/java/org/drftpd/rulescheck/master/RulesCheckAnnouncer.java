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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.sitebot.AbstractAnnouncer;
import org.drftpd.master.sitebot.AnnounceWriter;
import org.drftpd.master.sitebot.SiteBot;
import org.drftpd.master.sitebot.config.AnnounceConfig;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.UserFileException;
import org.drftpd.master.util.ReplacerUtils;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.rulescheck.master.event.RulesCheckEvent;
import org.drftpd.rulescheck.master.metadata.RuleViolation;
import org.drftpd.rulescheck.master.metadata.StageResult;
import org.drftpd.rulescheck.master.rules.RuleAction;
import org.drftpd.zipscript.master.RaceNameMasker;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.stream.Collectors;

/**
 * Announces releases that fail the rules check, one line per release: announce type rules.nuke when a nuke is
 * queued and that type has a line of its own for the path, otherwise rules.fail.
 */
public class RulesCheckAnnouncer extends AbstractAnnouncer {

    public static final String ANNOUNCE_TYPE = "rules.fail";

    public static final String ANNOUNCE_TYPE_NUKE = "rules.nuke";

    static final String KEY_NUKE = "rulescheck.fail.nuke";
    static final String KEY_INFO = "rulescheck.fail.info";
    static final String KEY_WARN = "rulescheck.fail.warn";

    private static final Logger logger = LogManager.getLogger(RulesCheckAnnouncer.class);

    private AnnounceConfig _config;
    private ResourceBundle _bundle;

    @Override
    public void initialise(AnnounceConfig config, ResourceBundle bundle) {
        _config = config;
        _bundle = bundle;
        AnnotationProcessor.process(this);
    }

    @Override
    public void stop() {
        AnnotationProcessor.unprocess(this);
    }

    @Override
    public String[] getEventTypes() {
        return new String[]{ANNOUNCE_TYPE, ANNOUNCE_TYPE_NUKE};
    }

    @Override
    public void setResourceBundle(ResourceBundle bundle) {
        _bundle = bundle;
    }

    @EventSubscriber
    public void onRulesCheckEvent(RulesCheckEvent event) {
        DirectoryHandle dir = event.getDirectory();
        AnnounceWriter writer = writer(_config, event.getResult(), dir);
        RulesCheckManager manager = RulesCheckManager.getManager();
        if (writer == null || manager == null) {
            return;
        }
        String group = "";
        try {
            group = String.valueOf(GlobalContext.getGlobalContext().getUserManager()
                    .getUserByName(event.getUsername()).getGroup());
        } catch (NoSuchUserException | UserFileException e) {
            logger.debug("Unable to look up the group of {}", event.getUsername(), e);
        }
        Map<String, Object> env = new HashMap<>(SiteBot.GLOBAL_ENV);
        fillResult(env, event.getResult(), manager.getSettings().announceMaxRules());
        fillUser(env, event.getUsername(), group, RaceNameMasker.load(), RaceNameMasker.sectionOf(dir));
        fillPath(env, writer.getPath(dir), writer.getSectionName(dir),
                GlobalContext.getGlobalContext().getSectionManager().lookup(dir).getColor());
        env.put("stage", StageResult.PROVISIONAL.equals(event.getResult().getStatus())
                ? event.getStage() + " (provisional)" : event.getStage());
        sayOutput(ReplacerUtils.jprintf(themeKey(event.getResult()), env, _bundle), writer);
    }

    /**
     * @return where the result is announced, null for nowhere. The default type does not count for rules.nuke: a nuke
     * must not appear in the default channel when rules.fail has another one, or is off
     */
    static AnnounceWriter writer(AnnounceConfig config, StageResult result, DirectoryHandle dir) {
        AnnounceWriter writer = strongest(result) == RuleAction.NUKE
                ? config.getOwnPathWriter(ANNOUNCE_TYPE_NUKE, dir) : null;
        return writer != null ? writer : config.getPathWriter(ANNOUNCE_TYPE, dir);
    }

    /** Names are chosen by users: a variable in one is text, and is not replaced in the announce */
    static String escape(String value) {
        return value == null ? null : value.replace("${", "$${");
    }

    static void fillPath(Map<String, Object> env, String path, String section, String color) {
        env.put("path", escape(path));
        env.put("section", escape(section));
        env.put("sectioncolor", color);
    }

    /** The user and group are masked as configured by hideuser.* in zipscript.conf */
    static void fillUser(Map<String, Object> env, String user, String group, RaceNameMasker masker, String section) {
        env.put("user", escape(masker.user(user, group, section)));
        env.put("group", escape(masker.groupOf(user, group, section)));
    }

    static void fillResult(Map<String, Object> env, StageResult result, int maxRules) {
        List<RuleViolation> shown = result.getViolations().stream().limit(maxRules).toList();
        int more = result.getViolations().size() - shown.size();
        String suffix = more > 0 ? " +" + more + " more" : "";
        env.put("ruleset", escape(result.getRuleSet()));
        env.put("version", escape(result.getVersion()));
        env.put("action", strongest(result).configName());
        env.put("ruleid", shown.stream().map(RuleViolation::getRuleId).collect(Collectors.joining(", ")) + suffix);
        env.put("message", escape(shown.stream()
                .map(v -> v.getMessage() + (v.getDetail().isEmpty() ? "" : " (" + v.getDetail() + ")"))
                .collect(Collectors.joining("; ")) + suffix));
    }

    static String themeKey(StageResult result) {
        return switch (strongest(result)) {
            case NUKE -> KEY_NUKE;
            case WARN -> KEY_WARN;
            case INFO -> KEY_INFO;
        };
    }

    private static RuleAction strongest(StageResult result) {
        return Arrays.stream(RuleAction.values())
                .filter(a -> result.getViolations().stream().anyMatch(v -> a.configName().equals(v.getAction())))
                .max(Comparator.naturalOrder()).orElse(RuleAction.INFO);
    }
}
