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
package org.drftpd.master.tests;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Helpers for the json compatibility fixtures in src/test/resources/json-compat.
 * <p>
 * The fixtures are files written by the json library DrFTPD uses to store users, groups, slaves, the nuke log and
 * the VFS. The tests read them through the production code and must keep passing, unchanged, when that library is
 * upgraded: no site may lose or misread data. Nothing here uses the json library directly.
 */
public final class JsonCompat {

    private JsonCompat() {
    }

    /**
     * @return the fixture directory or file, json-compat/{@code path} on the test classpath
     */
    public static Path fixture(String path) {
        URL url = JsonCompat.class.getResource("/json-compat/" + path);
        assertNotNull(url, "Missing fixture json-compat/" + path);
        try {
            return Path.of(url.toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Copies a fixture directory (recursively) to {@code target}, so the code under test never changes the fixtures.
     */
    public static void copyTree(Path source, Path target) throws IOException {
        try (Stream<Path> s = Files.walk(source)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path dest = target.resolve(source.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    public static void deleteTree(File dir) throws IOException {
        if (!dir.exists()) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir.toPath())) {
            List<Path> all = s.sorted(Comparator.reverseOrder()).toList();
            for (Path p : all) {
                Files.deleteIfExists(p);
            }
        }
    }

    public static Object field(Object o, String name) {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                // look in the super class
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalArgumentException("No field " + name + " in " + o.getClass());
    }

    /**
     * Asserts the value is exactly of the given class (a {@link Long} where an {@link Integer} was stored would break
     * the casts in the code) and equal to the expected value.
     */
    public static void assertTyped(Object expected, Object actual) {
        assertNotNull(actual, "expected " + expected);
        assertEquals(expected.getClass(), actual.getClass(), "type of " + actual);
        assertEquals(expected, actual);
    }

    /**
     * Fields that are {@code final transient} are set by the constructors or field initializers of the class and the
     * code relies on them never being null. An object read from json must have them too.
     */
    public static void assertFinalTransientFieldsSet(Object root) {
        walkDrftpdObjects(root, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static void walkDrftpdObjects(Object o, Set<Object> seen) {
        if (o == null || !seen.add(o)) {
            return;
        }
        if (o instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                walkDrftpdObjects(e.getKey(), seen);
                walkDrftpdObjects(e.getValue(), seen);
            }
            return;
        }
        if (o instanceof Collection<?> c) {
            for (Object e : c) {
                walkDrftpdObjects(e, seen);
            }
            return;
        }
        if (o.getClass().isArray()) {
            if (!o.getClass().getComponentType().isPrimitive()) {
                for (int i = 0; i < Array.getLength(o); i++) {
                    walkDrftpdObjects(Array.get(o, i), seen);
                }
            }
            return;
        }
        if (!o.getClass().getName().startsWith("org.drftpd.")) {
            return;
        }
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                int mod = f.getModifiers();
                if (Modifier.isStatic(mod)) {
                    continue;
                }
                f.setAccessible(true);
                Object v;
                try {
                    v = f.get(o);
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
                if (Modifier.isFinal(mod) && Modifier.isTransient(mod)) {
                    assertNotNull(v, c.getName() + "." + f.getName() + " is null after reading");
                }
                if (!Modifier.isTransient(mod)) {
                    walkDrftpdObjects(v, seen);
                }
            }
        }
    }

    /**
     * Compares the persistent state (all non static, non transient fields) of two object graphs. Values must have the
     * same classes, so an {@link Integer} read back as a {@link Long} is a difference.
     */
    public static void assertSameState(Object expected, Object actual) {
        List<String> diffs = new ArrayList<>();
        compare("", expected, actual, diffs, new IdentityHashMap<>());
        assertTrue(diffs.isEmpty(), "Differences after the round trip:\n" + String.join("\n", diffs));
    }

    private static void compare(String path, Object a, Object b, List<String> diffs, IdentityHashMap<Object, Object> seen) {
        if (a == null || b == null) {
            if (a != b) {
                diffs.add(path + ": " + a + " != " + b);
            }
            return;
        }
        if (a.getClass() != b.getClass()) {
            diffs.add(path + ": class " + a.getClass().getName() + " != " + b.getClass().getName() + " (" + a + " / " + b + ")");
            return;
        }
        if (seen.get(a) == b) {
            return;
        }
        seen.put(a, b);
        if (a instanceof AtomicInteger ai) {
            if (ai.get() != ((AtomicInteger) b).get()) {
                diffs.add(path + ": " + a + " != " + b);
            }
        } else if (a instanceof AtomicLong al) {
            if (al.get() != ((AtomicLong) b).get()) {
                diffs.add(path + ": " + a + " != " + b);
            }
        } else if (a instanceof AtomicBoolean ab) {
            if (ab.get() != ((AtomicBoolean) b).get()) {
                diffs.add(path + ": " + a + " != " + b);
            }
        } else if (a.getClass().isArray()) {
            int len = Array.getLength(a);
            if (len != Array.getLength(b)) {
                diffs.add(path + ": length " + len + " != " + Array.getLength(b));
                return;
            }
            for (int i = 0; i < len; i++) {
                compare(path + "[" + i + "]", Array.get(a, i), Array.get(b, i), diffs, seen);
            }
        } else if (a instanceof Map<?, ?> ma) {
            Map<?, ?> mb = (Map<?, ?>) b;
            if (ma.size() != mb.size() || !ma.keySet().equals(mb.keySet())) {
                diffs.add(path + ": keys " + ma.keySet() + " != " + mb.keySet());
                return;
            }
            for (Map.Entry<?, ?> e : ma.entrySet()) {
                compare(path + "{" + e.getKey() + "}", e.getValue(), mb.get(e.getKey()), diffs, seen);
            }
        } else if (a instanceof Set<?> sa) {
            if (!sa.equals(b)) {
                diffs.add(path + ": " + a + " != " + b);
            }
        } else if (a instanceof Collection<?> ca) {
            Collection<?> cb = (Collection<?>) b;
            if (ca.size() != cb.size()) {
                diffs.add(path + ": size " + ca.size() + " != " + cb.size());
                return;
            }
            Iterator<?> ib = cb.iterator();
            int i = 0;
            for (Object ea : ca) {
                compare(path + "[" + i++ + "]", ea, ib.next(), diffs, seen);
            }
        } else if (a.getClass().getName().startsWith("org.drftpd.")) {
            for (Class<?> c = a.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    int mod = f.getModifiers();
                    if (Modifier.isStatic(mod) || Modifier.isTransient(mod)) {
                        continue;
                    }
                    f.setAccessible(true);
                    try {
                        compare(path + "." + f.getName(), f.get(a), f.get(b), diffs, seen);
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        } else if (!a.equals(b)) {
            diffs.add(path + ": " + a + " != " + b);
        }
    }
}
