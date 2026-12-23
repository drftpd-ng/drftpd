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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Finds the classes registered for an extension point.
 * <p>
 * Every jar (core or plugin) lists the classes it provides for an extension point in
 * {@code META-INF/services/<fully qualified name of the extension point>}, one binary class
 * name per line, {@code #} starts a comment. This is the {@link java.util.ServiceLoader} file
 * format and location, so all jars on the classpath (including plugin jars in {@code build/})
 * are found the same way.
 * <p>
 * Unlike {@link java.util.ServiceLoader} the classes are only loaded, never instantiated:
 * many DrFTPD extension points are created later with constructor arguments, or are kept in a
 * name to class map, so they cannot be required to have a public no-argument constructor.
 * <p>
 * Command hooks are registered the same way under the name of the {@link CommandHook}
 * annotation: the file lists the classes that declare {@code @CommandHook} methods, and
 * {@link #findAnnotatedMethods(Class)} returns those methods.
 * <p>
 * A class that belongs to an extension point but is in none of these files is not loaded. An error
 * in the log names the class, its jar and the missing entry.
 */
public final class ServiceTypes {

    private static final Logger logger = LogManager.getLogger(ServiceTypes.class);

    public static final String PREFIX = "META-INF/services/";

    /** The missing entries already logged: the same lookups run again on every reload. */
    private static final Set<String> reported = ConcurrentHashMap.newKeySet();

    private ServiceTypes() {
    }

    /**
     * @return the concrete classes registered for {@code service}, in classpath and file order
     */
    public static <T> Set<Class<? extends T>> find(Class<T> service) {
        Set<Class<? extends T>> types = new LinkedHashSet<>();
        for (Class<?> c : load(service.getName())) {
            if (c == service || !service.isAssignableFrom(c)) {
                logger.error("{}{}: {} is not a subtype of {}, ignored", PREFIX, service.getName(), c.getName(),
                        service.getName());
                continue;
            }
            if (c.isInterface() || Modifier.isAbstract(c.getModifiers())) {
                logger.error("{}{}: {} is abstract or an interface, ignored", PREFIX, service.getName(), c.getName());
                continue;
            }
            types.add(c.asSubclass(service));
        }
        report(service.getName(), findUnregistered(service), "extends or implements " + service.getName());
        logger.debug("Found [{}] registered {} types", types.size(), service.getName());
        return types;
    }

    /**
     * @return the methods annotated with {@code annotation} that are declared by the classes
     * registered under the annotation's name
     */
    public static Set<Method> findAnnotatedMethods(Class<? extends Annotation> annotation) {
        Set<Method> methods = new LinkedHashSet<>();
        for (Class<?> c : load(annotation.getName())) {
            int before = methods.size();
            Method[] declared;
            try {
                declared = c.getDeclaredMethods();
            } catch (LinkageError e) {
                logger.error("{}{}: unable to read the methods of {}, ignored. Was it built for another version of "
                        + "DrFTPD?", PREFIX, annotation.getName(), c.getName(), e);
                continue;
            }
            for (Method m : declared) {
                if (m.isAnnotationPresent(annotation)) {
                    methods.add(m);
                }
            }
            if (methods.size() == before) {
                logger.error("{}{}: {} declares no @{} method, ignored", PREFIX, annotation.getName(), c.getName(),
                        annotation.getSimpleName());
            }
        }
        report(annotation.getName(), findUnregisteredAnnotated(annotation),
                "has a method with @" + annotation.getSimpleName());
        logger.debug("Found [{}] registered @{} methods", methods.size(), annotation.getSimpleName());
        return methods;
    }

    /**
     * @return the classes on the class path that can be created and belong to {@code service}, but are
     * not registered for it, each with the name of its jar
     */
    public static Map<String, String> findUnregistered(Class<?> service) {
        return withoutRegistered(ClassPath.INDEX.instantiableSubTypesOf(service.getName()), service.getName());
    }

    /**
     * @return the classes on the class path that declare a method with {@code annotation}, but are not
     * registered under its name, each with the name of its jar
     */
    public static Map<String, String> findUnregisteredAnnotated(Class<? extends Annotation> annotation) {
        return withoutRegistered(ClassPath.INDEX.typesWithMethodAnnotation(annotation.getName()), annotation.getName());
    }

    private static Map<String, String> withoutRegistered(Map<String, String> found, String name) {
        found.keySet().removeAll(classNames(name, classLoader()));
        return found;
    }

    private static void report(String name, Map<String, String> missing, String reason) {
        missing.forEach((className, source) -> {
            if (reported.add(name + ' ' + className)) {
                logger.error("{} in {} is NOT loaded: it {}, but no {}{} lists it. The author of the plugin has to "
                        + "add the line {} to that file in the jar, see UPGRADING.txt", className, source, reason,
                        PREFIX, name, className);
            }
        });
    }

    /** Read once, at the first lookup: the class path does not change while DrFTPD runs. */
    private static final class ClassPath {
        private static final ClassPathIndex INDEX = ClassPathIndex.ofJvmClassPath();
    }

    private static ClassLoader classLoader() {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        return cl != null ? cl : ServiceTypes.class.getClassLoader();
    }

    private static Set<String> classNames(String name, ClassLoader cl) {
        Set<String> classNames = new LinkedHashSet<>();
        Enumeration<URL> files;
        try {
            files = cl.getResources(PREFIX + name);
        } catch (IOException e) {
            logger.error("Unable to list {}{}", PREFIX, name, e);
            files = Collections.emptyEnumeration();
        }
        while (files.hasMoreElements()) {
            URL file = files.nextElement();
            try {
                classNames.addAll(parse(file));
            } catch (IOException e) {
                logger.error("Unable to read {}", file, e);
            }
        }
        return classNames;
    }

    private static Set<Class<?>> load(String name) {
        ClassLoader cl = classLoader();
        Set<Class<?>> classes = new LinkedHashSet<>();
        for (String className : classNames(name, cl)) {
            try {
                classes.add(Class.forName(className, false, cl));
            } catch (ClassNotFoundException | LinkageError e) {
                logger.error("{}{}: unable to load {}, ignored", PREFIX, name, className, e);
            }
        }
        return classes;
    }

    private static Set<String> parse(URL file) throws IOException {
        Set<String> names = new LinkedHashSet<>();
        try (InputStream in = file.openStream();
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int comment = line.indexOf('#');
                if (comment >= 0) {
                    line = line.substring(0, comment);
                }
                line = line.trim();
                if (!line.isEmpty()) {
                    names.add(line);
                }
            }
        }
        return names;
    }
}
