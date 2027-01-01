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
package org.drftpd.master.commands;

import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.master.event.AnnotationProcessor;
import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.common.extensibility.HookType;
import org.drftpd.common.util.ConfigLoader;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.permissions.Permission;
import org.drftpd.master.usermanager.NoSuchUserException;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.usermanager.UserFileException;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * @author djb61
 * @version $Id$
 */
public abstract class CommandInterface {

    private static final Logger logger = LogManager.getLogger(CommandInterface.class);

    protected String[] _featReplies;

    private Multimap<Integer, HookContainer> _postHooks;

    private Multimap<Integer, HookContainer> _preHooks;

    // Name of the handler method of this command (e.g. doUSER), set in initialize()
    private String _handlerMethod;

    public CommandInterface() {
        // Subscribe to events
        AnnotationProcessor.process(this);
    }

    public synchronized void initialize(String method, String pluginName, StandardCommandManager cManager) {
        Multimap<Integer, HookContainer> postHooks = MultimapBuilder.treeKeys().linkedListValues().build();
        Multimap<Integer, HookContainer> preHooks = MultimapBuilder.treeKeys().linkedListValues().build();
        Set<Method> hooksMethods = GlobalContext.getHooksMethods();

        logger.debug("[{}:{}] Looking for hooks to attach", pluginName, method);
        try {
            for (Method annotatedMethod : hooksMethods) {
                Class<?> declaringClass = annotatedMethod.getDeclaringClass();
                CommandHook annotation = annotatedMethod.getAnnotation(CommandHook.class);
                int priority = annotation.priority();
                List<String> commands = Arrays.asList(annotation.commands());
                boolean handleClass = commands.contains(method) || commands.contains("*");
                if (!handleClass) {
                    logger.debug("[{}:{}] Skipping hook {} not wanted", pluginName, method, annotatedMethod.getName());
                    continue;
                }
                // Sometimes we need to inject the command manager and sometimes not.
                Constructor<?> declaredConstructor = declaringClass.getDeclaredConstructors()[0];
                boolean needManager = declaredConstructor.getParameterCount() == 1;
                Constructor<?> constructor = needManager ? declaringClass.getConstructor(CommandManagerInterface.class)
                        : declaringClass.getConstructor();
                Object hookClass = needManager ? constructor.newInstance(cManager) : constructor.newInstance();
                HookType type = annotation.type();
                if (type.equals(HookType.PRE)) {
                    preHooks.put(priority, new HookContainer(annotatedMethod, hookClass));
                } else {
                    postHooks.put(priority, new HookContainer(annotatedMethod, hookClass));
                }
            }
        } catch (Exception e) {
            logger.error("Failed to load plugins for {} extension point 'PreHook or postHook'", pluginName, e);
        }
        logger.debug("[{}:{}] Loaded [{}] prehooks and [{}] posthooks", pluginName, method, preHooks.size(), postHooks.size());
        for (Map.Entry<Integer, HookContainer> pair : preHooks.entries()) {
            logger.debug("[{}:{}] prehook registered [{}:{}]", pluginName, method, pair.getKey(), pair.getValue().getMethod().getName());
        }
        for (Map.Entry<Integer, HookContainer> pair : postHooks.entries()) {
            logger.debug("[{}:{}] posthook registered [{}:{}]", pluginName, method, pair.getKey(), pair.getValue().getMethod().getName());
        }
        _preHooks = preHooks;
        _postHooks = postHooks;
        _handlerMethod = method;
    }

    protected void doPostHooks(CommandRequestInterface request, CommandResponseInterface response) {
        for (HookContainer hook : _postHooks.values()) {
            Method m = hook.getMethod();
            try {
                m.invoke(hook.getHookInterfaceInstance(), request, response);
            } catch (Exception e) {
                // Not that important, this just means that this post hook failed and we'll just move onto the next one
                logger.error("Error while loading/invoking posthook [{}], reason: {}", m.toString(), e.getCause());
                logger.error(e.toString());
            }
        }
    }

    protected CommandRequestInterface doPreHooks(CommandRequestInterface request) {
        request.setAllowed(true);
        for (HookContainer hook : _preHooks.values()) {
            Method m = hook.getMethod();
            try {
                CommandRequestInterface result = (CommandRequestInterface) m.invoke(hook.getHookInterfaceInstance(), new Object[]{request});
                if (result == null) {
                    throw new IllegalStateException("prehook returned no request");
                }
                request = result;
            } catch (Exception e) {
                // A pre hook that fails could not do its check, so the request must not go through
                Throwable cause = (e instanceof InvocationTargetException && e.getCause() != null) ? e.getCause() : e;
                logger.error("Prehook [{}] failed for command [{}], denying the request", m, request.getCommand(), cause);
                denyAfterFailedPreHook(request);
                break;
            }
        }
        return request;
    }

    private void denyAfterFailedPreHook(CommandRequestInterface request) {
        // Keep the response of a pre hook that already denied the request
        if (request.isAllowed() && request instanceof CommandRequest) {
            // Login commands reply "not logged in", the others "requested action not taken".
            // Use the handler method, command names can be changed in the configuration
            boolean login = "doUSER".equals(_handlerMethod) || "doPASS".equals(_handlerMethod)
                    || "doIDNT".equals(_handlerMethod);
            ((CommandRequest) request).setDeniedResponse(login
                    ? StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED")
                    : new CommandResponse(550, "Request denied: a server check failed, see the server log"));
        }
        request.setAllowed(false);
    }

    protected User getUserObject(String user) throws NoSuchUserException, UserFileException {
        return GlobalContext.getGlobalContext().getUserManager().getUserByName(user);
    }

    /**
     * @return the handler method of this command (e.g. doUSER), null before initialize()
     */
    protected String getHandlerMethod() {
        return _handlerMethod;
    }

    public String[] getFeatReplies() {
        return _featReplies;
    }

    protected boolean checkCustomPermission(CommandRequest request, String permissionName, String defaultPermission) {
        String permissionString = request.getProperties().getProperty(permissionName, defaultPermission);
        User user;
        try {
            user = request.getUserObject();
        } catch (NoSuchUserException | UserFileException e) {
            logger.warn("", e);
            return false;
        }
        return new Permission(permissionString).check(user);
    }

    /**
     * Called when the command instance has been unloaded from the parent command map. At this
     * point the command is no longer referenced or accessible, this method performs any cleanup
     * required at this point.
     */
    protected void unload() {
        AnnotationProcessor.unprocess(this);
    }
}
