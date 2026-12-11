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
package org.drftpd.master.io;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Going back from 5.0 to 4.0.x keeps the data: every json-compat fixture of this module is read and written again
 * with {@link JsonData}, then read with json-io 4.14.2 exactly as DrFTPD 4.0.x reads its files
 * ({@code new JsonReader(in).readObject()}), and the persistent state (every non static, non transient field, with
 * the exact classes) must be the one 5.0 read. The fixture as 4.x wrote it is compared the same way, so both versions
 * read the files alike.
 * <p>
 * json-io 4.14.2 (package com.cedarsoftware.util.io) is copied to target/json-io-4.14 by the build and loaded on its
 * own class loader; the DrFTPD classes come from the test class path.
 * <p>
 * The same test is in the plugins that have json-compat fixtures, they cannot use the test classes of drftpd-master.
 */
public class JsonDowngradeTest {

    private static final Path JSON_IO_414 = Path.of("target", "json-io-4.14", "json-io-4.14.2.jar");

    private static URLClassLoader json414;

    @BeforeAll
    public static void loadJsonIo414() throws Exception {
        assertTrue(Files.isRegularFile(JSON_IO_414), JSON_IO_414.toAbsolutePath() + " is missing, the build copies it");
        json414 = new URLClassLoader(new URL[]{JSON_IO_414.toUri().toURL()}, JsonDowngradeTest.class.getClassLoader());
    }

    @AfterAll
    public static void closeJsonIo414() throws Exception {
        json414.close();
    }

    /** Reads json as DrFTPD 4.0.x does */
    private static Object read414(byte[] json) throws Exception {
        Class<?> reader = json414.loadClass("com.cedarsoftware.util.io.JsonReader");
        assertNotEquals(reader.getClassLoader(), JsonDowngradeTest.class.getClassLoader());
        try (AutoCloseable r = (AutoCloseable) reader.getConstructor(InputStream.class)
                .newInstance(new ByteArrayInputStream(json))) {
            return reader.getMethod("readObject").invoke(r);
        }
    }

    @TestFactory
    public Stream<DynamicTest> json414ReadsWhat50Writes() throws Exception {
        URL url = JsonDowngradeTest.class.getResource("/json-compat");
        assertNotNull(url, "Missing json-compat fixtures");
        Path root = Path.of(url.toURI());
        List<Path> files;
        try (Stream<Path> s = Files.walk(root)) {
            files = s.filter(Files::isRegularFile).sorted().toList();
        }
        assertFalse(files.isEmpty());
        return files.stream().map(f -> DynamicTest.dynamicTest(root.relativize(f).toString(), () -> {
            byte[] written4x = Files.readAllBytes(f);
            Object read50;
            try (InputStream in = new ByteArrayInputStream(written4x)) {
                read50 = JsonData.read(in, Object.class);
            }
            assertSameState(read50, read414(written4x), "the file as 4.x wrote it");
            ByteArrayOutputStream written50 = new ByteArrayOutputStream();
            JsonData.write(written50, read50);
            assertSameState(read50, read414(written50.toByteArray()), "the file as 5.0 writes it");
        }));
    }

    /**
     * Compares the persistent state of two object graphs. Values must have the same classes, so an {@link Integer}
     * read back as a {@link Long} is a difference. An object of a class that is not there (the data of a plugin that
     * is not installed) is a map in both, json-io's own map class in each version.
     */
    private static void assertSameState(Object expected, Object actual, String what) {
        List<String> diffs = new ArrayList<>();
        compare("", expected, actual, diffs, new IdentityHashMap<>());
        assertTrue(diffs.isEmpty(), "json-io 4.14.2 reads " + what + " differently:\n" + String.join("\n", diffs));
    }

    private static boolean isJsonIoMap(Object o) {
        return o instanceof Map<?, ?> && (o.getClass() == LinkedHashMap.class
                || o.getClass().getName().startsWith("com.cedarsoftware."));
    }

    private static void compare(String path, Object a, Object b, List<String> diffs, IdentityHashMap<Object, Object> seen) {
        if (a == null || b == null) {
            if (a != b) {
                diffs.add(path + ": " + a + " != " + b);
            }
            return;
        }
        // The slave file counts of a directory (#494) are written as {"@type":"int","value":n}. They are compared as
        // numbers: the two json-io versions may not give the same Number class, and VirtualFileSystemDirectory converts
        // any Number to Integer when it loads them (normalizeSlaveRefCounts)
        if (path.contains("._slaveRefCounts{") && a instanceof Number na && b instanceof Number nb) {
            if (na.longValue() != nb.longValue()) {
                diffs.add(path + ": " + a + " != " + b);
            }
            return;
        }
        if (a.getClass() != b.getClass() && !(isJsonIoMap(a) && isJsonIoMap(b))) {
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
