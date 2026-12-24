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
import org.drftpd.rulescheck.master.rules.RuleAction;
import org.drftpd.rulescheck.master.rules.RuleLimits;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * rulescheck.conf. An invalid value is logged and replaced by its default.
 *
 * @param enabled          whether releases are checked on MKD and SITE PRE
 * @param files            the ruleset.N files, in order of N, and the lines that are not valid
 * @param invalid          the problem of each of the files that is not valid
 * @param maxAction        the strongest action taken
 * @param packSettle       minutes from the end of the race to the final packaging result
 * @param packProvisional  whether the packaging result at the end of the race is announced too
 * @param barEnabled       whether listings of checked releases have a status entry
 * @param barDirectory     whether that entry is a directory, or a file
 * @param announceMaxRules most rules named in one announce
 * @param queueMax         most releases waiting for a check
 * @param limits           limits on the rule files
 */
public record RulesCheckSettings(boolean enabled, List<String> files, Map<String, String> invalid,
                                 RuleAction maxAction, int packSettle, boolean packProvisional, boolean barEnabled,
                                 boolean barDirectory, int announceMaxRules, int queueMax, RuleLimits limits) {

    private static final Logger logger = LogManager.getLogger(RulesCheckSettings.class);

    private static final Pattern RULE_SET_KEY = Pattern.compile("ruleset\\.([1-9]\\d{0,5})");
    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]*\\.rules");

    static final RulesCheckSettings DISABLED =
            new RulesCheckSettings(false, List.of(), Map.of(), RuleAction.WARN, 10, false, false, true, 3, 1000,
                    RuleLimits.DEFAULT);

    static RulesCheckSettings read(Properties cfg) {
        TreeMap<Integer, String> files = new TreeMap<>();
        Map<String, String> invalid = new LinkedHashMap<>();
        List<String> invalidKeys = new ArrayList<>();
        for (String key : cfg.stringPropertyNames()) {
            Matcher m = RULE_SET_KEY.matcher(key);
            if (m.matches()) {
                String file = cfg.getProperty(key).trim();
                if (!FILE_NAME.matcher(file).matches()) {
                    // Not dropped: the rule set is missing, and SITE RULESET -status has to say so
                    files.put(Integer.valueOf(m.group(1)), key + "=" + file);
                    invalid.put(key + "=" + file, "expected the name of a .rules file in config/plugins/rulescheck");
                } else if (files.containsValue(file)) {
                    logger.warn("rulescheck.conf: {}={} ignored, the file is listed twice", key, file);
                } else {
                    files.put(Integer.valueOf(m.group(1)), file);
                }
            } else if (key.startsWith("ruleset")) {
                invalidKeys.add(key);
                invalid.put(key, "expected ruleset.<number> in rulescheck.conf");
            }
        }
        List<String> all = new ArrayList<>(files.values());
        invalidKeys.stream().sorted().forEach(all::add);
        RuleLimits d = RuleLimits.DEFAULT;
        return new RulesCheckSettings(
                flag(cfg, "enabled", false),
                all,
                invalid,
                maxAction(cfg.getProperty("actions.max", "warn").trim()),
                number(cfg, "pack.settle", 10, 0, 1440),
                flag(cfg, "pack.announce.provisional", false),
                flag(cfg, "bar.enabled", false),
                flag(cfg, "bar.directory", true),
                number(cfg, "announce.max.rules", 3, 1, 50),
                number(cfg, "queue.max", 1000, 1, 100000),
                new RuleLimits(
                        number(cfg, "limits.file.kb", d.fileKb(), 1, 10240),
                        number(cfg, "limits.rules", d.rules(), 1, 10000),
                        number(cfg, "limits.regex.length", d.regexLength(), 1, 10000),
                        number(cfg, "limits.regex.millis", d.regexMillis(), 1, 1000)));
    }

    private static RuleAction maxAction(String value) {
        for (RuleAction action : RuleAction.values()) {
            if (action.configName().equalsIgnoreCase(value)) {
                return action;
            }
        }
        logger.warn("rulescheck.conf: actions.max={} is not available, using warn (possible: info, warn)", value);
        return RuleAction.WARN;
    }

    private static boolean flag(Properties cfg, String key, boolean def) {
        String value = cfg.getProperty(key, "").trim();
        if (value.equalsIgnoreCase("true") || value.equalsIgnoreCase("false")) {
            return value.equalsIgnoreCase("true");
        }
        if (!value.isEmpty()) {
            logger.warn("rulescheck.conf: {}={} is not true or false, using {}", key, value, def);
        }
        return def;
    }

    private static int number(Properties cfg, String key, int def, int min, int max) {
        String value = cfg.getProperty(key, "").trim();
        if (value.isEmpty()) {
            return def;
        }
        try {
            int number = Integer.parseInt(value);
            if (number >= min && number <= max) {
                return number;
            }
        } catch (NumberFormatException e) {
            // logged below
        }
        logger.warn("rulescheck.conf: {}={} is not a number from {} to {}, using {}", key, value, min, max, def);
        return def;
    }
}
