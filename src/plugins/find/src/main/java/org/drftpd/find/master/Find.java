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
package org.drftpd.find.master;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bushe.swing.event.annotation.AnnotationProcessor;
import org.drftpd.common.misc.CaseInsensitiveHashMap;
import org.drftpd.common.util.Bytes;
import org.drftpd.find.master.action.ActionInterface;
import org.drftpd.find.master.action.NukeAction;
import org.drftpd.find.master.option.OptionInterface;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.*;
import org.drftpd.master.commands.nuke.NukeBeans;
import org.drftpd.master.commands.nuke.NukeUtils;
import org.drftpd.master.indexation.AdvancedSearchParams;
import org.drftpd.master.indexation.IndexEngineInterface;
import org.drftpd.master.indexation.IndexException;
import org.drftpd.master.network.Session;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.conf.DatedSection;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.reflections.Reflections;

import java.io.FileNotFoundException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

/**
 * @author pyrrhic
 * @author mog
 * @author fr0w
 * @author scitz0
 * @version $Id$
 */
public class Find extends CommandInterface {

    public static final Logger logger = LogManager.getLogger(Find.class);

    private ResourceBundle _bundle;

    private final CaseInsensitiveHashMap<String, OptionInterface> _optionsMap = new CaseInsensitiveHashMap<>();
    private final CaseInsensitiveHashMap<String, String> _optionsHelp = new CaseInsensitiveHashMap<>();
    private final CaseInsensitiveHashMap<String, ActionInterface> _actionsMap = new CaseInsensitiveHashMap<>();

    public void initialize(String method, String pluginName, StandardCommandManager cManager) {
        super.initialize(method, pluginName, cManager);
        _bundle = cManager.getResourceBundle();

        // Subscribe to events
        AnnotationProcessor.process(this);

        // Load all options
        Set<Class<? extends OptionInterface>> options = new Reflections("org.drftpd").getSubTypesOf(OptionInterface.class);
        logger.debug("We have found [{}] OptionInterface SubTypes", options.size());
        try {
            for (Class<? extends OptionInterface> option : options) {
                logger.debug("Loading OptionInterface {}", option.getName());
                OptionInterface optionInterface = option.getConstructor().newInstance();
                _optionsHelp.putAll(optionInterface.getOptions());
                for (String optionName : optionInterface.getOptions().keySet()) {
                    _optionsMap.put("-" + optionName, optionInterface);
                }
            }
        } catch (Exception e) {
            logger.error("Failed to load options for org.drftpd.master.commands.find extension point 'Option'"
                    + ", possibly the org.drftpd.master.commands.find"
                    + " extension point definition has changed in the plugin.xml", e);
        }

        Set<Class<? extends ActionInterface>> actions = new Reflections("org.drftpd").getSubTypesOf(ActionInterface.class);
        logger.debug("We have found [{}] ActionInterface SubTypes", actions.size());
        try {
            for (Class<? extends ActionInterface> action : actions) {
                logger.debug("Loading ActionInterface {}", action.getName());
                ActionInterface actionInterface = action.getConstructor().newInstance();
                _actionsMap.put("-" + actionInterface.name(), actionInterface);
            }
        } catch (Exception e) {
            logger.error("Failed to load options for org.drftpd.master.commands.find extension point 'Action'"
                    + ", possibly the org.drftpd.master.commands.find"
                    + " extension point definition has changed in the plugin.xml", e);
        }
        logger.debug("We have {} options and {} actions registered", _optionsMap.size(), _actionsMap.size());
    }

    public CommandResponse doFIND(CommandRequest request) throws ImproperUsageException {

        if (!request.hasArgument()) {
            throw new ImproperUsageException();
        }

        AdvancedSearchParams params = new AdvancedSearchParams();

        Session session = request.getSession();

        User user = session.getUserNull(request.getUser());

        List<ActionInterface> actions = new ArrayList<>();

        FindSettings settings = new FindSettings(request);

        LinkedList<String> args = new LinkedList<>(Arrays.asList(request.getArgument().split("\\s+")));

        if (args.isEmpty()) {
            throw new ImproperUsageException();
        }

        if (args.peek().equalsIgnoreCase("options")) {

            // Remove the first argument
            args.remove();


            if (args.peek() != null) {
                String option = args.poll();
                if (_optionsHelp.containsKey(option)) {
                    return new CommandResponse(200, _optionsHelp.get(option));
                } else {
                    throw new ImproperUsageException();
                }
            }
            CommandResponse response = new CommandResponse(200, "The following options are available:");

            StringBuilder line = new StringBuilder();
            for (String optionName : _optionsMap.keySet().stream().sorted().collect(Collectors.toList())) {
                if (line.length() > 0) {
                    line.append(", ");
                }
                line.append(optionName);
                if (line.length() > 80) {
                    response.addComment(line);
                    line.setLength(0);
                }
            }
            if (line.length() > 0) {
                response.addComment(line);
            }
            return response;
        }
        if (args.peek().equalsIgnoreCase("actions")) {

            // Remove the first argument
            args.remove();

            CommandResponse response = new CommandResponse(200, "The following actions are available:");

            StringBuilder line = new StringBuilder();
            for (String actionName : _actionsMap.keySet().stream().sorted().collect(Collectors.toList())) {
                if (line.length() > 0) {
                    line.append(", ");
                }
                line.append(actionName);
                if (line.length() > 80) {
                    response.addComment(line);
                    line.setLength(0);
                }
            }
            if (line.length() > 0) {
                response.addComment(line);
            }
            return response;
        }

        while (!args.isEmpty()) {
            String arg = args.poll();

            if (_optionsMap.containsKey(arg)) {
                // Check if arg matches any of the loaded options
                try {
                    OptionInterface option = _optionsMap.get(arg);
                    option.executeOption(arg, getArgs(args), params, settings);
                } catch (ImproperUsageException e) {
                    logger.debug("Option = {}", arg, e);
                    return new CommandResponse(501, e.getMessage() != null ? e.getMessage() : "Invalid argument for " + arg);
                } catch (Exception e) {
                    logger.debug("Option = {}", arg, e);
                    return new CommandResponse(500, e.getMessage());
                }
            } else if (_actionsMap.containsKey(arg)) {
                // Check if arg matches any of the loaded actions
                ActionInterface permAction = _actionsMap.get(arg);
                String permKey = actionPermissionKey(request.getProperties(), permAction.name());
                if (!checkCustomPermission(request, permKey, defaultActionPermission(permAction.name()))) {
                    return new CommandResponse(500, "You do not have the proper permissions for " + arg);
                }
                try {
                    ActionInterface action = _actionsMap.get(arg);
                    action.initialize(arg, getArgs(args));
                    actions.add(action);
                } catch (ImproperUsageException e) {
                    logger.debug("Action = {}", arg, e);
                    return new CommandResponse(501, e.getMessage() != null ? e.getMessage() : "Invalid argument for " + arg);
                } catch (Exception e) {
                    logger.debug("Action = {}", arg, e);
                    return new CommandResponse(500, e.getMessage());
                }
            } else {
                // Switch doesn't exist
                throw new ImproperUsageException();
            }
        }

        if (settings.getDupe() != null) {
            // Dupes are directories, an option that only matches files would silently find nothing
            if (settings.getFileOnlyOption() != null) {
                return new CommandResponse(500, "Option " + settings.getFileOnlyOption().toLowerCase()
                        + " only matches files and can not be combined with -dupe, dupes are directories");
            }
            // -dupe acts on whole releases in bulk: only printing, -wipe and -nuke are allowed, and the
            // actions that change something need their own dupe permission on top of the action permission
            for (ActionInterface action : actions) {
                String name = action.name().toLowerCase();
                if (!DupeUtils.isDupeActionAllowed(name)) {
                    return new CommandResponse(500, "Action -" + name + " can not be combined with -dupe,"
                            + " only -print, -printf, -wipe and -nuke can");
                }
            }
            for (ActionInterface action : actions) {
                String permission = DupeUtils.dupeActionPermission(action.name());
                if (permission != null && !checkCustomPermission(request, permission, "=siteop")) {
                    return new CommandResponse(500, "You do not have the proper permissions for -dupe -"
                            + action.name().toLowerCase());
                }
            }
        } else if (actions.isEmpty()) {
            throw new ImproperUsageException();
        }

        // Get all results, we filter out hidden inodes later
        params.setLimit(0);

        IndexEngineInterface ie = GlobalContext.getGlobalContext().getIndexEngine();
        Map<String, String> inodes;

        try {
            inodes = ie.advancedFind(settings.getDirectoryHandle(), params, "doFIND");
        } catch (IndexException e) {
            logger.error("Find failed: {}", e.getMessage(), e);
            return new CommandResponse(550, e.getMessage());
        } catch (IllegalArgumentException e) {
            logger.info(e.getMessage());
            return new CommandResponse(550, e.getMessage());
        }

        Map<String, Object> env = new HashMap<>();

        if (settings.getDupe() != null) {
            return doDupe(request, user, settings, actions, inodes, env);
        }

        CommandResponse response = new CommandResponse(200, "Find complete!");

        if (inodes.isEmpty()) {
            response.addComment(session.jprintf(_bundle, "find.empty", env, user.getName()));
        } else {
            LinkedList<String> responses = new LinkedList<>();
            int results = 0;
            boolean observePrivPath = request.getProperties().getProperty("observe.privpath", "true").equalsIgnoreCase("true");

            InodeHandle inode;
            for (Map.Entry<String, String> item : inodes.entrySet()) {
                if (results == settings.getLimit()) {
                    break;
                }
                try {
                    inode = item.getValue().equals("d") ? new DirectoryHandle(item.getKey().substring(0, item.getKey().length() - 1)) : new FileHandle(item.getKey());
                    if (observePrivPath ? inode.isHidden(user) : inode.isHidden(null)) {
                        continue;
                    }
                    env.put("name", inode.getName());
                    env.put("path", inode.getPath());
                    env.put("owner", inode.getUsername());
                    env.put("group", inode.getGroup());
                    env.put("size", Bytes.formatBytes(inode.getSize()));
                    for (ActionInterface action : actions) {
                        if ((inode.isFile() && action.execInFiles()) || (inode.isDirectory() && action.execInDirs())) {
                            logger.debug("Action {} executing on {}", action.getClass(), inode.getPath());
                            String text = action.exec(request, inode);
                            if (!settings.getQuiet() || action.failed()) {
                                responses.add(text);
                            }
                        }
                    }
                    results++;
                } catch (FileNotFoundException e) {
                    logger.warn("Index contained an unexistent inode: {}", item.getKey());
                }
            }

            if (results == 0) {
                response.addComment(session.jprintf(_bundle, "find.empty", env, user.getName()));
            } else {
                env.put("limit", settings.getLimit());
                env.put("results", results);
                response.addComment(session.jprintf(_bundle, "find.header", env, user.getName()));

                for (String line : responses) {
                    response.addComment(line);
                }
            }
        }

        return response;
    }

    /**
     * Handles the -dupe option: groups the found release directories by name, keeps one copy of every
     * dupe according to the keep policy and only runs the actions on the other copies.
     * Recently modified copies are skipped, see {@link DupeUtils#run}.
     * Without any action this is a dry run that only lists the dupes.
     * The limit applies to the number of dupe groups.
     */
    private CommandResponse doDupe(CommandRequest request, User user, FindSettings settings,
                                   List<ActionInterface> actions, Map<String, String> inodes, Map<String, Object> env) {
        Session session = request.getSession();
        Pattern exclude;
        try {
            exclude = DupeUtils.compileExclude(settings.getDupeExclude());
        } catch (PatternSyntaxException e) {
            logger.error("Invalid dupe.exclude pattern in find.conf", e);
            return new CommandResponse(500, "Invalid dupe.exclude pattern: " + e.getMessage());
        }
        long minAge;
        try {
            minAge = DupeUtils.parseMinAge(settings.getDupeMinAge());
        } catch (IllegalArgumentException e) {
            logger.error("Invalid dupe.min.age in find.conf: {}", e.getMessage());
            logger.debug("Invalid dupe.min.age in find.conf", e);
            return new CommandResponse(500, "Invalid find.conf: " + e.getMessage());
        }
        boolean observePrivPath = request.getProperties().getProperty("observe.privpath", "true").equalsIgnoreCase("true");

        List<DupeUtils.Copy> dirs = new ArrayList<>();
        for (Map.Entry<String, String> item : inodes.entrySet()) {
            if (!item.getValue().equals("d")) {
                continue;
            }
            String path = item.getKey();
            if (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            // Nuked releases are ignored, they are not dupes of the release that replaced them
            if (!NukeUtils.getPathWithoutNukePrefix(path).equals(path)) {
                continue;
            }
            try {
                DirectoryHandle dir = new DirectoryHandle(path);
                if (observePrivPath ? dir.isHidden(user) : dir.isHidden(null)) {
                    continue;
                }
                long lastModified = dir.lastModified();
                long creationTime = dir.creationTime();
                // Inodes without a creation time fall back to their last modification.
                // Note: adding a child lowers a directory's creation time to the child's (see
                // VirtualFileSystemDirectory.addChild), so a copy remerged from a slave with old file
                // mtimes can look created before the original upload and be kept as "first created".
                dirs.add(new DupeUtils.Copy(dir.getPath(), creationTime > 0 ? creationTime : lastModified, lastModified));
            } catch (FileNotFoundException e) {
                logger.warn("Index contained an unexistent inode: {}", item.getKey());
            }
        }

        // Only releases are compared: not section dirs, dated dirs or sub dirs of releases
        List<DupeUtils.Copy> releases = DupeUtils.removeNested(DupeUtils.filterReleaseDirs(dirs, this::lookupSection));
        List<DupeUtils.DupeGroup> groups = DupeUtils.findDupes(releases, settings.getDupe(), exclude);

        CommandResponse response = new CommandResponse(200, actions.isEmpty()
                ? "Find complete! Dry run, nothing was changed." : "Find complete!");
        if (groups.isEmpty()) {
            response.addComment(session.jprintf(_bundle, "find.empty", env, user.getName()));
            return response;
        }

        DupeUtils.DupeFileSystem fs = new DupeUtils.DupeFileSystem() {
            @Override
            public OptionalLong lastModified(String path) {
                try {
                    return OptionalLong.of(new DirectoryHandle(path).lastModified());
                } catch (FileNotFoundException e) {
                    return OptionalLong.empty();
                }
            }

            @Override
            public Collection<DupeUtils.Inode> children(String path) {
                List<DupeUtils.Inode> children = new ArrayList<>();
                try {
                    for (InodeHandle inode : new DirectoryHandle(path).getInodeHandlesUnchecked()) {
                        try {
                            children.add(new DupeUtils.Inode(inode.getPath(), inode.lastModified(), inode.isDirectory()));
                        } catch (FileNotFoundException e) {
                            // Removed while walking, nothing to check
                        }
                    }
                } catch (FileNotFoundException e) {
                    return List.of();
                }
                return children;
            }
        };
        DupeUtils.DupeActor actor = actions.isEmpty() ? null : copy -> {
            List<String> lines = new ArrayList<>();
            for (ActionInterface action : actions) {
                try {
                    DirectoryHandle dir = new DirectoryHandle(copy.path());
                    // NukeAction refuses a name that is in the nuke log (the first copy nuked, or an earlier nuke
                    // of the name), report it as a skip instead of a failed action
                    if (action instanceof NukeAction && NukeBeans.getNukeBeans().findName(copy.name()) != null) {
                        lines.add("    SKIP (name already nuked) " + copy.path());
                        continue;
                    }
                    logger.debug("Action {} executing on dupe {}", action.getClass(), dir.getPath());
                    String text = action.exec(request, dir);
                    if (!settings.getQuiet() || action.failed()) {
                        lines.add("    " + text);
                    }
                } catch (RuntimeException e) {
                    logger.warn("Action {} failed on dupe {}", action.getClass(), copy.path(), e);
                    lines.add("    " + action.name() + " failed on " + copy.path() + ": " + e.getMessage());
                }
            }
            return lines;
        };
        DupeUtils.RunResult result = DupeUtils.run(groups, settings.getLimit(), settings.getQuiet(),
                System.currentTimeMillis(), minAge, fs, actor);

        env.put("limit", settings.getLimit());
        env.put("results", result.groups());
        response.addComment(session.jprintf(_bundle, "find.dupe.header", env, user.getName()));
        for (String line : result.lines()) {
            response.addComment(line);
        }
        return response;
    }

    /**
     * @return the section layout of the directory for the -dupe release depth check, null when unknown
     */
    private DupeUtils.SectionInfo lookupSection(String path) {
        try {
            SectionInterface section = GlobalContext.getGlobalContext().getSectionManager().lookup(new DirectoryHandle(path));
            if (section == null || section.getBaseDirectory() == null) {
                return null;
            }
            return new DupeUtils.SectionInfo(section.getBaseDirectory().getPath(),
                    section instanceof DatedSection dated ? dated.getDateFormat() : null);
        } catch (RuntimeException e) {
            logger.debug("No section found for {}", path, e);
            return null;
        }
    }

    /**
     * Gets all arguments for this option/action. Multiple args must be enclosed with '"'.
     * <p>
     * The <tt>LinkedList</tt> containing all arguments.
     *
     * @return A String array containing all arguments belonging to this option/action.
     * Null if LinkedList does not contain any more elements or if next element
     * starts with the '-' character.
     * @throws ImproperUsageException Thrown if end '"' is missing.
     */
    private String[] getArgs(LinkedList<String> text) throws ImproperUsageException {
        if (text.isEmpty() || text.peek().startsWith("-")) {
            return null;
        }
        StringBuilder args = new StringBuilder(text.poll());
        if (args.charAt(0) == '"') {
            args = new StringBuilder(args.substring(1));
            while (true) {
                if (args.toString().endsWith("\"")) {
                    args = new StringBuilder(args.substring(0, args.length() - 1));
                    break;
                } else if (text.isEmpty()) {
                    throw new ImproperUsageException();
                } else {
                    args.append(" ").append(text.poll());
                }
            }
        }
        return args.toString().split(" ");
    }

    /**
     * Returns the key of the permission line for an action in the command config (e.g. "wipe" or
     * "sendToSlaves" for the -wipe / -sendToSlaves actions), matched case-insensitively, or the
     * lower cased action name when the config has no line for it.
     */
    static String actionPermissionKey(java.util.Properties props, String actionName) {
        for (String key : props.stringPropertyNames()) {
            if (key.equalsIgnoreCase(actionName)) {
                return key;
            }
        }
        return actionName.toLowerCase();
    }

    /**
     * Permission used when the command config has no line for an action: actions that only print
     * are open to everyone, delete still goes through the VFS delete permissions, every other
     * action (nuke, unnuke, wipe, slave transfers...) is restricted to siteops.
     */
    static String defaultActionPermission(String actionName) {
        switch (actionName.toLowerCase()) {
            case "print":
            case "printf":
            case "delete":
                return "*";
            default:
                return "=siteop";
        }
    }
}
