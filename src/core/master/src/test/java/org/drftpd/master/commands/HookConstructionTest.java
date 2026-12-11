/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.drftpd.master.commands;

import org.drftpd.common.extensibility.CommandHook;
import org.drftpd.master.commands.usermanagement.expireduser.ExpiredUserPostHook;
import org.drftpd.master.commands.usermanagement.notes.NotesPostHook;
import org.drftpd.master.util.ThemeResourceBundle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.reflections.Reflections;
import org.reflections.scanners.MethodAnnotationsScanner;
import org.reflections.util.ClasspathHelper;
import org.reflections.util.ConfigurationBuilder;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hook classes are created by {@link CommandInterface#initialize}: through their (CommandManagerInterface)
 * constructor when the first declared constructor takes one parameter, otherwise through the no-argument one.
 * No other method of a hook class is called, so a theme bundle set anywhere else stays null and every
 * jprintf of that hook prints its raw key (as SITE USER did for the notes and expiry lines).
 */
public class HookConstructionTest {

    @TempDir
    Path themeDir;

    private CommandManagerInterface manager(ThemeResourceBundle bundle) {
        return (CommandManagerInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CommandManagerInterface.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getResourceBundle")) {
                        return bundle;
                    }
                    if (method.getName().equals("toString")) {
                        return "test manager";
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /** Same steps as CommandInterface.initialize() */
    private static Object createLikeCommandInterface(Class<?> hookClass, CommandManagerInterface manager) throws Exception {
        Constructor<?> declaredConstructor = hookClass.getDeclaredConstructors()[0];
        boolean needManager = declaredConstructor.getParameterCount() == 1;
        Constructor<?> constructor = needManager ? hookClass.getConstructor(CommandManagerInterface.class)
                : hookClass.getConstructor();
        return needManager ? constructor.newInstance(manager) : constructor.newInstance();
    }

    private ThemeResourceBundle themes() throws Exception {
        Files.writeString(themeDir.resolve("test.theme.default"), "hooktest=ok\n");
        return new ThemeResourceBundle(themeDir.toString());
    }

    @Test
    public void notesAndExpiryHooksGetTheThemeBundle() throws Exception {
        ThemeResourceBundle bundle = themes();
        for (Class<?> hookClass : List.of(NotesPostHook.class, ExpiredUserPostHook.class)) {
            Object hook = createLikeCommandInterface(hookClass, manager(bundle));
            Field field = hookClass.getDeclaredField("_bundle");
            field.setAccessible(true);
            assertSame(bundle, field.get(hook), hookClass.getSimpleName());
        }
    }

    @Test
    public void everyHookWithAThemeBundleGetsItFromItsConstructor() throws Exception {
        ThemeResourceBundle bundle = themes();
        Reflections reflections = new Reflections(new ConfigurationBuilder()
                .setUrls(ClasspathHelper.forPackage("org.drftpd"))
                .setScanners(new MethodAnnotationsScanner()));
        Set<Class<?>> hookClasses = new TreeSet<>((a, b) -> a.getName().compareTo(b.getName()));
        for (Method method : reflections.getMethodsAnnotatedWith(CommandHook.class)) {
            hookClasses.add(method.getDeclaringClass());
        }
        assertTrue(hookClasses.size() > 5, "hook classes found: " + hookClasses);
        List<String> unset = new ArrayList<>();
        for (Class<?> hookClass : hookClasses) {
            List<Field> bundleFields = new ArrayList<>();
            for (Field field : hookClass.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && ResourceBundle.class.isAssignableFrom(field.getType())) {
                    bundleFields.add(field);
                }
            }
            if (bundleFields.isEmpty()) {
                continue;
            }
            Object hook = createLikeCommandInterface(hookClass, manager(bundle));
            for (Field field : bundleFields) {
                field.setAccessible(true);
                if (field.get(hook) == null) {
                    unset.add(hookClass.getName() + "." + field.getName());
                }
            }
        }
        assertEquals(List.of(), unset, "theme bundle fields left null when the hook is created");
    }
}
