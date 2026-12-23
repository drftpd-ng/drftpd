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
package org.drftpd.common.extensibility;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ServiceTypesTest {

    public interface Point {
    }

    public interface Unregistered {
    }

    public static class Forgotten implements Unregistered {
    }

    public static class Gone {
    }

    public static class OldHook {
        @CommandHook(commands = "doSITE_TEST", type = HookType.PRE)
        public void old(Gone gone) {
        }
    }

    public static class ForgottenHook {
        @CommandHook(commands = "doSITE_TEST", type = HookType.PRE)
        public void pre() {
        }
    }

    public static class First implements Point {
    }

    public static class Second implements Point {
        public Second(String needsAnArgument) {
        }
    }

    public abstract static class Abstract implements Point {
    }

    public static class NotAPoint {
    }

    public static class Hooks {
        @CommandHook(commands = "doSITE_TEST", type = HookType.PRE)
        public void pre() {
        }

        @CommandHook(commands = "doSITE_TEST", type = HookType.POST)
        public void post() {
        }

        public void notAHook() {
        }
    }

    @Test
    public void findsRegisteredConcreteSubtypesInFileOrder() {
        // comments, blank lines and duplicates are skipped; abstract classes, classes that do not
        // implement the extension point and missing classes are ignored; no constructor is needed
        assertEquals(List.of(First.class, Second.class), List.copyOf(ServiceTypes.find(Point.class)));
    }

    @Test
    public void reportsClassesWithoutAnEntry() {
        assertEquals(Set.of(), ServiceTypes.findUnregistered(Point.class).keySet());
        assertEquals(Set.of(Forgotten.class.getName()), ServiceTypes.findUnregistered(Unregistered.class).keySet());
        assertTrue(ServiceTypes.findUnregisteredAnnotated(CommandHook.class).containsKey(ForgottenHook.class.getName()));
        assertFalse(ServiceTypes.findUnregisteredAnnotated(CommandHook.class).containsKey(Hooks.class.getName()));
    }

    @Test
    public void aHookClassThatCannotBeReadDoesNotStopTheOthers() throws Exception {
        // like a plugin built for another version: the parameter type of its method does not exist any more
        String gone = ServiceTypesTest.class.getName() + "$Gone";
        ClassLoader parent = getClass().getClassLoader();
        ClassLoader loader = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(gone)) {
                    throw new ClassNotFoundException(name);
                }
                if (name.equals(OldHook.class.getName())) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded != null) {
                        return loaded;
                    }
                    try (InputStream in = parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
                        byte[] bytes = in.readAllBytes();
                        return defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                return super.loadClass(name, resolve);
            }
        };
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            Set<String> found = ServiceTypes.findAnnotatedMethods(CommandHook.class).stream()
                    .map(m -> m.getDeclaringClass().getSimpleName()).collect(Collectors.toSet());
            assertEquals(Set.of("Hooks"), found);
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    @Test
    public void nothingRegistered() {
        assertTrue(ServiceTypes.find(Unregistered.class).isEmpty());
    }

    @Test
    public void findsAnnotatedMethodsOfRegisteredClasses() {
        Set<Method> methods = ServiceTypes.findAnnotatedMethods(CommandHook.class);
        assertEquals(Set.of("Hooks#pre", "Hooks#post", "OldHook#old"), methods.stream()
                .map(m -> m.getDeclaringClass().getSimpleName() + "#" + m.getName()).collect(Collectors.toSet()));
    }
}
