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
package org.drftpd.master.commands;

import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pre hook that fails could not do its check, so the request must be denied.
 */
public class PreHookFailureTest {

    public static class Hooks {
        int laterCalls = 0;

        public CommandRequestInterface allow(CommandRequest request) {
            return request;
        }

        public CommandRequestInterface fail(CommandRequest request) {
            throw new NullPointerException("check could not be done");
        }

        public CommandRequestInterface deny(CommandRequest request) {
            request.setAllowed(false);
            request.setDeniedResponse(new CommandResponse(530, "denied by an earlier hook"));
            return request;
        }

        public CommandRequestInterface returnNull(CommandRequest request) {
            return null;
        }

        public CommandRequestInterface later(CommandRequest request) {
            laterCalls++;
            return request;
        }
    }

    private static class TestCommand extends CommandInterface {
    }

    private static TestCommand commandWithPreHooks(Hooks hooks, String... methods) throws Exception {
        return commandWithPreHooks("doRETR", hooks, methods);
    }

    private static TestCommand commandWithPreHooks(String handlerMethod, Hooks hooks, String... methods) throws Exception {
        Multimap<Integer, HookContainer> preHooks = MultimapBuilder.treeKeys().linkedListValues().build();
        int priority = 1;
        for (String name : methods) {
            Method m = Hooks.class.getMethod(name, CommandRequest.class);
            preHooks.put(priority++, new HookContainer(m, hooks));
        }
        TestCommand command = new TestCommand();
        Field field = CommandInterface.class.getDeclaredField("_preHooks");
        field.setAccessible(true);
        field.set(command, preHooks);
        Field handler = CommandInterface.class.getDeclaredField("_handlerMethod");
        handler.setAccessible(true);
        handler.set(command, handlerMethod);
        return command;
    }

    private static CommandRequest newRequest() {
        return new CommandRequest("file.txt", "RETR", new DirectoryHandle("/"), "user");
    }

    @Test
    public void loginCommandsGetNotLoggedInWhenAPreHookThrows() throws Exception {
        for (String handler : new String[]{"doUSER", "doPASS", "doIDNT"}) {
            Hooks hooks = new Hooks();
            // The command name can be changed in the configuration, the handler method decides
            CommandRequest login = new CommandRequest("alice", "RENAMED", new DirectoryHandle("/"), "alice");
            CommandRequestInterface request = commandWithPreHooks(handler, hooks, "fail").doPreHooks(login);
            assertFalse(request.isAllowed());
            assertEquals(530, request.getDeniedResponse().getCode(), handler);
        }
    }

    @Test
    public void otherHandlerNamedLikeALoginCommandGets550() throws Exception {
        Hooks hooks = new Hooks();
        CommandRequest renamed = new CommandRequest("x", "USER", new DirectoryHandle("/"), "alice");
        CommandRequestInterface request = commandWithPreHooks("doSITE_HELP", hooks, "fail").doPreHooks(renamed);
        assertFalse(request.isAllowed());
        assertEquals(550, request.getDeniedResponse().getCode());
    }

    @Test
    public void allowedWhenAllPreHooksPass() throws Exception {
        Hooks hooks = new Hooks();
        CommandRequestInterface request = commandWithPreHooks(hooks, "allow", "later").doPreHooks(newRequest());
        assertTrue(request.isAllowed());
        assertEquals(1, hooks.laterCalls);
    }

    @Test
    public void deniedWhenAPreHookThrows() throws Exception {
        Hooks hooks = new Hooks();
        CommandRequestInterface request = commandWithPreHooks(hooks, "allow", "fail", "later").doPreHooks(newRequest());
        assertFalse(request.isAllowed());
        assertNotNull(request.getDeniedResponse());
        assertEquals(550, request.getDeniedResponse().getCode());
        assertTrue(request.getDeniedResponse().getMessage().contains("see the server log"));
        // The remaining pre hooks are not run once the request is denied
        assertEquals(0, hooks.laterCalls);
    }

    @Test
    public void earlierDenyResponseIsKeptWhenAPreHookThrows() throws Exception {
        Hooks hooks = new Hooks();
        CommandRequestInterface request = commandWithPreHooks(hooks, "deny", "fail").doPreHooks(newRequest());
        assertFalse(request.isAllowed());
        assertEquals(530, request.getDeniedResponse().getCode());
    }

    @Test
    public void deniedWhenAPreHookReturnsNoRequest() throws Exception {
        Hooks hooks = new Hooks();
        CommandRequestInterface request = commandWithPreHooks(hooks, "returnNull", "later").doPreHooks(newRequest());
        assertNotNull(request);
        assertFalse(request.isAllowed());
        assertEquals(550, request.getDeniedResponse().getCode());
    }
}
