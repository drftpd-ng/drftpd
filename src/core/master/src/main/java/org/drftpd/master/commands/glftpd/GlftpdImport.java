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
package org.drftpd.master.commands.glftpd;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.ImproperUsageException;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.glftpd.GlftpdConverter;
import org.drftpd.master.glftpd.GlftpdImporter;
import org.drftpd.master.glftpd.GlftpdPlan;
import org.drftpd.master.glftpd.GlftpdSite;
import org.drftpd.master.glftpd.PermissionGroups;
import org.drftpd.master.usermanager.AbstractUserManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Properties;

/**
 * SITE GLFTPDIMPORT [apply]: imports the users and groups of the glftpd files an admin has copied into
 * config/glftpd-import. Without "apply" it only tells what it would do.
 * <p>
 * The directory is fixed, so that the command can't be used to read other files of the master.
 */
public class GlftpdImport extends CommandInterface {

    private static final Logger logger = LogManager.getLogger(GlftpdImport.class);

    static final String DIRECTORY = "config/glftpd-import";

    static final String PERMISSION_FILE = "perms.conf.review";

    public CommandResponse doSITE_GLFTPDIMPORT(CommandRequest request) throws ImproperUsageException {
        boolean apply = false;
        if (request.hasArgument()) {
            if (!request.getArgument().trim().equalsIgnoreCase("apply")) {
                throw new ImproperUsageException();
            }
            apply = true;
        }
        if (apply) {
            logger.info("'{}' runs the glftpd import", request.getUser());
        }
        Map<String, String> rights;
        try {
            rights = PermissionGroups.read(Path.of(ConfigLoader.configPath("config")));
        } catch (IOException e) {
            // without them a group of glftpd could be given rights by its name
            logger.error("Unable to read the configuration to find the groups with rights", e);
            return new CommandResponse(550, "Unable to read the configuration, nothing was done");
        }
        return run(Path.of(ConfigLoader.configPath(DIRECTORY)), (AbstractUserManager) GlobalContext.getGlobalContext().getUserManager(),
                ConfigLoader.loadConfig("defaultuser.conf"), rights, apply);
    }

    static synchronized CommandResponse run(Path dir, AbstractUserManager users, Properties defaults,
                                            Map<String, String> rights, boolean apply) {
        Path conf = dir.resolve("glftpd.conf");
        if (!Files.isRegularFile(conf)) {
            return new CommandResponse(550, "No " + DIRECTORY + "/glftpd.conf. Copy glftpd.conf, etc/passwd, "
                    + "etc/group, ftp-data/users and ftp-data/groups of glftpd into " + DIRECTORY);
        }
        GlftpdPlan plan;
        try {
            plan = GlftpdConverter.convert(GlftpdSite.load(conf, dir));
        } catch (IOException | RuntimeException e) {
            // neither the reply nor the log may quote a line with a password hash
            logger.error("Unable to read the glftpd files: {}", e.getClass().getName());
            return new CommandResponse(550, "Unable to read the glftpd files: " + e.getClass().getSimpleName());
        }
        CommandResponse response = StandardCommandManager.genericResponse("RESPONSE_200_COMMAND_OK");
        plan.getItems().forEach(item -> response.addComment(item.toLine()));
        new GlftpdImporter(users, defaults, rights, apply).run(plan).forEach(response::addComment);
        if (apply) {
            response.addComment(writePermissions(dir.resolve(PERMISSION_FILE), plan));
        } else {
            response.addComment("Nothing was changed. SITE GLFTPDIMPORT apply creates them and writes "
                    + DIRECTORY + "/" + PERMISSION_FILE);
        }
        return response;
    }

    private static String writePermissions(Path file, GlftpdPlan plan) {
        try {
            Files.write(file, plan.getPermissions(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            return "Review " + DIRECTORY + "/" + PERMISSION_FILE + " and copy what you want into perms.conf";
        } catch (FileAlreadyExistsException e) {
            return DIRECTORY + "/" + PERMISSION_FILE + " exists, not overwritten";
        } catch (IOException e) {
            logger.error("Unable to write {}", file, e);
            return "Unable to write " + DIRECTORY + "/" + PERMISSION_FILE;
        }
    }
}
