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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.Master;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.indexation.LuceneEngine;

import java.io.File;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.StringJoiner;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * SITE DOCTOR: read-only checks of the configuration and the state of the site, one line per finding
 * (docs/rfc/0009-operations-tooling.md, part 1).
 */
public class Doctor extends CommandInterface {

    private static final Logger logger = LogManager.getLogger(Doctor.class);

    private static final Pattern SUMMARY = Pattern.compile("\\d+ OK, \\d+ WARN, \\d+ FAIL");

    private static final String FTP_COMMANDS = "config/commands/ftp";

    private static final String IRC_COMMANDS = "config/commands/irc";

    public CommandResponse doSITE_DOCTOR(CommandRequest request) throws ImproperUsageException {
        String scope = request.hasArgument() ? request.getArgument().trim().toLowerCase(Locale.ROOT) : "all";
        List<CheckResult> results = new ArrayList<>();
        switch (scope) {
            case "all" -> {
                config(results);
                slaves(results);
                results.addAll(guarded(IndexCheck.NAME, () -> IndexCheck.run(
                        GlobalContext.getGlobalContext().getIndexEngine().getStatus(),
                        Path.of(LuceneEngine.INDEX_DIR))));
            }
            case "config" -> config(results);
            case "slaves" -> slaves(results);
            case "upgrade" -> results.addAll(guarded(UpgradeCheck.NAME, () -> UpgradeCheck.run(configDirectory())));
            default -> throw new ImproperUsageException();
        }
        return report(results);
    }

    private static void config(List<CheckResult> results) {
        results.addAll(guarded(CommandDefinitionCheck.NAME, () -> {
            Master master = GlobalContext.getConnectionManager();
            return CommandDefinitionCheck.run(FTP_COMMANDS, master.getCommands(),
                    master.getCommandManager() instanceof StandardCommandManager manager
                            ? manager.getCommandHandlersMap().keySet() : null);
        }));
        // only there when the sitebot is installed
        if (new File(ConfigLoader.configPath(IRC_COMMANDS)).isDirectory()) {
            results.addAll(guarded(CommandDefinitionCheck.NAME,
                    () -> CommandDefinitionCheck.run(IRC_COMMANDS, null, null)));
        }
        results.addAll(guarded(NetworkCheck.NAME, () -> {
            Properties cfg = GlobalContext.getConfig().getMainProperties();
            return NetworkCheck.run(cfg, Master.checkBindIPOnReload(cfg), pasvAddr());
        }));
        results.addAll(guarded(TlsCheck.NAME, () -> TlsCheck.run(GlobalContext.getConfig().getMainProperties(),
                GlobalContext.getGlobalContext().getSSLContext() != null, Instant.now())));
        results.addAll(guarded(UpgradeCheck.NAME, () -> UpgradeCheck.summary(configDirectory())));
    }

    private static Path configDirectory() {
        return Path.of(ConfigLoader.configPath("config"));
    }

    private static void slaves(List<CheckResult> results) {
        results.addAll(guarded(SlaveCheck.NAME,
                () -> SlaveCheck.run(GlobalContext.getGlobalContext().getSlaveManager().getSlaves())));
    }

    private static String pasvAddr() {
        try {
            return GlobalContext.getConfig().getPasvAddress();
        } catch (NullPointerException e) {
            return null; // how getPasvAddress() says that it is unset
        }
    }

    /** Runs a check. One that breaks is reported as a FAIL, so that the others still run. */
    static List<CheckResult> guarded(String name, Supplier<List<CheckResult>> check) {
        try {
            return check.get();
        } catch (RuntimeException e) {
            logger.error("SITE DOCTOR: the check '{}' failed", name, e);
            return List.of(CheckResult.fail(name, "the check itself failed, see the log: " + e));
        }
    }

    static CommandResponse report(List<CheckResult> results) {
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        addResults(response, results);
        return response;
    }

    /**
     * Adds results to the reply of SITE DOCTOR. For plugins with checks of their own, in a POST hook of
     * doSITE_DOCTOR. The summary stays the last line and counts them too.
     */
    public static void addResults(CommandResponse response, List<CheckResult> results) {
        response.getComment().removeIf(line -> SUMMARY.matcher(line).matches());
        results.forEach(result -> response.addComment(result.toLine()));
        StringJoiner summary = new StringJoiner(", ");
        for (CheckResult.Level level : CheckResult.Level.values()) {
            summary.add(response.getComment().stream().filter(l -> l.startsWith(level + " ")).count() + " " + level);
        }
        response.addComment(summary.toString());
    }
}
