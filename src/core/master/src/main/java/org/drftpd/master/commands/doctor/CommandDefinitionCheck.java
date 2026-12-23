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

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandInterface;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.StandardCommandManager;

import java.io.File;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

import static org.drftpd.common.util.ConfigLoader.configPath;

/**
 * Checks that every command defined in a directory of config/commands has a loadable class and method.
 * <p>
 * The files are read from disk, so this also tells whether the next SITE RELOAD would load them. The command classes
 * are not instantiated: a constructor may subscribe to events or start work, and SITE DOCTOR must not change anything.
 * A class that can't be instantiated is found through {@code loaded} instead, the commands that are really available.
 */
final class CommandDefinitionCheck {

    static final String NAME = "commands";

    private static final String[] REQUIRED = {"plugin", "class", "method", "perms"};

    private CommandDefinitionCheck() {
    }

    /**
     * @param directory the directory of the definitions, e.g. config/commands/ftp
     * @param running   the definitions read at startup or by the last SITE RELOAD, null when not known
     * @param loaded    the names of the commands of {@code running} that could be loaded, null when not known
     */
    static List<CheckResult> run(String directory, Map<String, Properties> running, Set<String> loaded) {
        if (!new File(configPath(directory)).isDirectory()) {
            return List.of(CheckResult.fail(NAME, directory + " does not exist"));
        }
        HashMap<String, Properties> definitions;
        try {
            definitions = GlobalContext.loadCommandConfig(directory);
        } catch (RuntimeException e) {
            // stops the master at startup
            return List.of(CheckResult.fail(NAME, directory + " can't be read: " + rootMessage(e)));
        }

        List<CheckResult> results = new ArrayList<>();
        for (Map.Entry<String, Properties> definition : new TreeMap<>(definitions).entrySet()) {
            String name = definition.getKey();
            String problem = problem(definition.getValue());
            if (problem == null && running != null && loaded != null
                    && definition.getValue().equals(running.get(name)) && !loaded.contains(name)) {
                problem = "its class failed to start at the last load, see \"Failed to add command handler\" in the log";
            }
            if (problem != null) {
                results.add(CheckResult.fail(NAME, "'" + name + "' in " + directory + ": " + problem));
            }
        }
        if (results.isEmpty()) {
            results.add(CheckResult.ok(NAME, definitions.size() + " definitions in " + directory));
        }
        return results;
    }

    /** @return why {@link StandardCommandManager#initialize} would not load this definition, null when it would */
    static String problem(Properties definition) {
        for (String key : REQUIRED) {
            if (definition.getProperty(key) == null) {
                return "no '" + key + "' line, the commands can't be loaded without it";
            }
        }
        String className = definition.getProperty("plugin") + "." + definition.getProperty("class");
        String methodName = definition.getProperty("method");
        try {
            Class<?> clazz = Class.forName(className, false, StandardCommandManager.class.getClassLoader());
            if (!CommandInterface.class.isAssignableFrom(clazz) || Modifier.isAbstract(clazz.getModifiers())) {
                return "class " + className + " is not a command class";
            }
            clazz.getConstructor();
            clazz.getMethod(methodName, CommandRequest.class);
            return null;
        } catch (ClassNotFoundException e) {
            return "class " + className + " not found";
        } catch (NoSuchMethodException e) {
            return "class " + className + " has no usable " + (e.getMessage() != null && e.getMessage().contains("<init>")
                    ? "public constructor" : "method " + methodName);
        } catch (LinkageError e) {
            return "class " + className + " can't be loaded: " + e;
        }
    }

    /** The message of the innermost cause: loadCommandConfig wraps the exception that names the problem. */
    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage() != null ? t.getMessage() : t.toString();
    }
}
