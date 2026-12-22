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
package org.drftpd.common.extensibility;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ClassPathIndexTest {

    public interface Point {
    }

    public interface SubPoint extends Point {
    }

    public abstract static class Base implements SubPoint {
    }

    public static class Plugin extends Base {
    }

    public static class Hook {
        @CommandHook(commands = "doSITE_TEST", type = HookType.PRE)
        public void pre() {
        }
    }

    static final Point ANONYMOUS = new Point() {
    };

    @TempDir
    Path dir;

    private Path jar(String name, Class<?>... classes) throws IOException {
        Path jar = dir.resolve(name);
        Files.createDirectories(jar.getParent());
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream zip = new JarOutputStream(out)) {
            for (Class<?> c : classes) {
                String file = c.getName().replace('.', '/') + ".class";
                zip.putNextEntry(new JarEntry(file));
                try (InputStream in = c.getClassLoader().getResourceAsStream(file)) {
                    in.transferTo(zip);
                }
                zip.closeEntry();
            }
        }
        return jar;
    }

    @Test
    public void findsIndirectSubTypesAcrossJarsAndNamesTheJar() throws IOException {
        ClassPathIndex index = new ClassPathIndex(List.of(
                jar("lib/core.jar", Point.class, SubPoint.class, Base.class),
                jar("lib/plugin.jar", Plugin.class, ANONYMOUS.getClass())));
        // not the interface, the abstract class or the anonymous class
        assertEquals(Map.of(Plugin.class.getName(), "plugin.jar"), index.instantiableSubTypesOf(Point.class.getName()));
    }

    @Test
    public void findsClassesWithAnnotatedMethods() throws IOException {
        ClassPathIndex index = new ClassPathIndex(List.of(jar("lib/hooks.jar", Hook.class, Plugin.class)));
        assertEquals(Map.of(Hook.class.getName(), "hooks.jar"), index.typesWithMethodAnnotation(CommandHook.class.getName()));
    }

    @Test
    public void readsLibrariesOnlyFromTheBuildDirectory() throws IOException {
        // Test has no org.drftpd name: in lib it is a library, in build the plugin of somebody else
        assertEquals(0, new ClassPathIndex(List.of(jar("lib/other.jar", Test.class))).size());
        assertEquals(1, new ClassPathIndex(List.of(jar("build/other.jar", Test.class))).size());
    }

    @Test
    public void unreadableFilesAreSkipped() throws IOException {
        Path broken = dir.resolve("broken.jar");
        Files.writeString(broken, "not a jar");
        Path classes = dir.resolve("classes");
        Files.createDirectories(classes);
        Files.writeString(classes.resolve("Broken.class"), "not a class");
        ClassPathIndex index = new ClassPathIndex(List.of(broken, classes, dir.resolve("missing.jar"),
                jar("lib/hooks.jar", Hook.class)));
        assertEquals(1, index.size());
    }

    @Test
    public void skipsClassPathElementsThatAreNoPath() {
        String classPath = String.join(File.pathSeparator, "a.jar", "", "bad\0name", "b.jar");
        assertEquals(List.of(Path.of("a.jar"), Path.of("b.jar")), ClassPathIndex.paths(classPath));
    }

    @Test
    public void readsTheClassPathOfTheJvm() {
        ClassPathIndex index = ClassPathIndex.ofJvmClassPath();
        assertTrue(index.instantiableSubTypesOf(Point.class.getName()).keySet().containsAll(Set.of(Plugin.class.getName())));
    }
}
