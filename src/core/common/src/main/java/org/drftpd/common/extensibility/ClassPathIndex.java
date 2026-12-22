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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.constant.ClassDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * The DrFTPD and plugin classes that are on the class path, read from the class files without
 * loading them. {@link ServiceTypes} compares it with the entries in {@code META-INF/services}, to
 * report a class that nobody registered: without an entry it is never loaded, and nothing else
 * would tell.
 */
final class ClassPathIndex {

    private static final Logger logger = LogManager.getLogger(ClassPathIndex.class);

    private static final String PACKAGE_PATH = "org/drftpd/";
    /** The directory of the runtime that holds the jars of DrFTPD and of the plugins. */
    private static final String PLUGIN_DIRECTORY = "build";

    /**
     * @param parents           the superclass and the interfaces
     * @param instantiable      false for interfaces, abstract, anonymous and local classes
     * @param methodAnnotations the annotations found on the methods the class declares
     * @param source            file name of the jar, or path of the directory
     */
    private record Type(List<String> parents, boolean instantiable, Set<String> methodAnnotations, String source) {
    }

    private final Map<String, Type> types = new HashMap<>();
    private final Map<String, List<String>> children = new HashMap<>();

    ClassPathIndex(Collection<Path> classPath) {
        for (Path entry : classPath) {
            try {
                if (Files.isDirectory(entry)) {
                    addDirectory(entry);
                } else if (Files.isRegularFile(entry)) {
                    addJar(entry);
                }
            } catch (IOException | RuntimeException e) {
                logger.warn("Unable to check {} for classes without an entry in META-INF/services", entry, e);
            }
        }
        types.forEach((name, type) -> type.parents()
                .forEach(parent -> children.computeIfAbsent(parent, k -> new ArrayList<>()).add(name)));
    }

    static ClassPathIndex ofJvmClassPath() {
        return new ClassPathIndex(paths(System.getProperty("java.class.path", "")));
    }

    static List<Path> paths(String classPath) {
        List<Path> paths = new ArrayList<>();
        for (String entry : classPath.split(File.pathSeparator)) {
            if (!entry.isEmpty()) {
                try {
                    paths.add(Path.of(entry));
                } catch (InvalidPathException e) {
                    // java leaves dir/* as it is when dir holds no jar
                    logger.debug("Class path element {} skipped", entry);
                }
            }
        }
        return paths;
    }

    int size() {
        return types.size();
    }

    /** @return the classes that can be created and extend or implement {@code service}, with their jar */
    Map<String, String> instantiableSubTypesOf(String service) {
        Map<String, String> found = new TreeMap<>();
        Set<String> seen = new HashSet<>();
        Deque<String> todo = new ArrayDeque<>(children.getOrDefault(service, List.of()));
        while (!todo.isEmpty()) {
            String name = todo.pop();
            if (seen.add(name)) {
                Type type = types.get(name);
                if (type.instantiable()) {
                    found.put(name, type.source());
                }
                todo.addAll(children.getOrDefault(name, List.of()));
            }
        }
        return found;
    }

    /** @return the classes that declare a method with {@code annotation}, with their jar */
    Map<String, String> typesWithMethodAnnotation(String annotation) {
        Map<String, String> found = new TreeMap<>();
        types.forEach((name, type) -> {
            if (type.methodAnnotations().contains(annotation)) {
                found.put(name, type.source());
            }
        });
        return found;
    }

    private void addDirectory(Path directory) throws IOException {
        List<Path> files;
        try (Stream<Path> walk = Files.walk(directory)) {
            files = walk.filter(p -> isClass(p.getFileName().toString())).toList();
        }
        for (Path file : files) {
            add(Files.readAllBytes(file), directory.toString(), file.toString());
        }
    }

    private void addJar(Path jar) throws IOException {
        try (JarFile file = new JarFile(jar.toFile())) {
            List<JarEntry> entries = file.stream().toList();
            if (!isPluginDirectory(jar) && entries.stream().noneMatch(e -> e.getName().startsWith(PACKAGE_PATH))) {
                // a library
                return;
            }
            for (JarEntry entry : entries) {
                if (isClass(entry.getName()) && !entry.getName().startsWith("META-INF/")) {
                    try (InputStream in = file.getInputStream(entry)) {
                        add(in.readAllBytes(), jar.getFileName().toString(), entry.getName());
                    }
                }
            }
        }
    }

    private static boolean isPluginDirectory(Path jar) {
        Path parent = jar.toAbsolutePath().normalize().getParent();
        return parent != null && parent.getFileName() != null
                && PLUGIN_DIRECTORY.equals(parent.getFileName().toString());
    }

    private static boolean isClass(String fileName) {
        return fileName.endsWith(".class") && !fileName.endsWith("module-info.class")
                && !fileName.endsWith("package-info.class");
    }

    private void add(byte[] bytes, String source, String fileName) {
        try {
            ClassModel model = ClassFile.of().parse(bytes);
            List<String> parents = new ArrayList<>();
            model.superclass().ifPresent(c -> parents.add(name(c.asInternalName())));
            model.interfaces().forEach(c -> parents.add(name(c.asInternalName())));
            boolean instantiable = !model.flags().has(AccessFlag.INTERFACE) && !model.flags().has(AccessFlag.ABSTRACT)
                    && model.findAttribute(Attributes.enclosingMethod()).isEmpty();
            Set<String> annotations = new HashSet<>();
            for (MethodModel method : model.methods()) {
                method.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent(a -> {
                    for (Annotation annotation : a.annotations()) {
                        annotations.add(name(annotation.classSymbol()));
                    }
                });
            }
            // the first one on the class path is the one java loads
            types.putIfAbsent(name(model.thisClass().asInternalName()),
                    new Type(List.copyOf(parents), instantiable, Set.copyOf(annotations), source));
        } catch (IllegalArgumentException e) {
            logger.warn("Unable to read {} of {}, it is not checked for a missing entry in META-INF/services",
                    fileName, source, e);
        }
    }

    private static String name(String internalName) {
        return internalName.replace('/', '.');
    }

    private static String name(ClassDesc desc) {
        String descriptor = desc.descriptorString();
        return name(descriptor.substring(1, descriptor.length() - 1));
    }
}
