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
package org.drftpd.master.commands.doctor;

import org.drftpd.common.util.ConfigUpgradeCheck;
import org.drftpd.common.util.ConfigUpgradeCheck.Finding;
import org.drftpd.common.util.ConfigUpgradeCheck.Level;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Tells what the configuration files of the site miss compared with the .dist files of this version.
 */
final class UpgradeCheck {

    static final String NAME = "upgrade";

    /** Longest list of settings in one line, which also has to fit in an IRC message. */
    private static final int MAX_LENGTH = 250;

    private UpgradeCheck() {
    }

    /** @return one line per finding, notes included, for SITE DOCTOR upgrade */
    static List<CheckResult> run(Path config) {
        List<Finding> findings = findings(config);
        if (findings.isEmpty()) {
            return List.of(nothingMissing());
        }
        return findings.stream().map(finding -> new CheckResult(switch (finding.level()) {
            case NOTE -> CheckResult.Level.OK;
            case WARN -> CheckResult.Level.WARN;
            case FAIL -> CheckResult.Level.FAIL;
        }, NAME, finding.file() + ": " + finding.message() + items(finding.items()))).toList();
    }

    /** @return a single line, for the checks of everything */
    static List<CheckResult> summary(Path config) {
        List<Finding> problems = findings(config).stream().filter(finding -> finding.level() != Level.NOTE).toList();
        if (problems.isEmpty()) {
            return List.of(nothingMissing());
        }
        String message = problems.size() + " to look at in your own configuration files, see SITE DOCTOR upgrade";
        return List.of(problems.stream().anyMatch(finding -> finding.level() == Level.FAIL)
                ? CheckResult.fail(NAME, message) : CheckResult.warn(NAME, message));
    }

    private static CheckResult nothingMissing() {
        return CheckResult.ok(NAME, "your configuration files miss nothing of this version");
    }

    private static List<Finding> findings(Path config) {
        try {
            return ConfigUpgradeCheck.run(config);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String items(List<String> items) {
        if (items.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder(": ").append(items.get(0));
        for (int i = 1; i < items.size(); i++) {
            if (text.length() + items.get(i).length() > MAX_LENGTH) {
                return text.append(" and ").append(items.size() - i).append(" more, drftpd-config-check shows all").toString();
            }
            text.append(", ").append(items.get(i));
        }
        return text.toString();
    }
}
