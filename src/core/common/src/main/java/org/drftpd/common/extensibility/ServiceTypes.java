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
import java.util.Set;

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
 */
public final class ServiceTypes {

    private static final Logger logger = LogManager.getLogger(ServiceTypes.class);

    public static final String PREFIX = "META-INF/services/";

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
            for (Method m : c.getDeclaredMethods()) {
                if (m.isAnnotationPresent(annotation)) {
                    methods.add(m);
                }
            }
            if (methods.size() == before) {
                logger.error("{}{}: {} declares no @{} method, ignored", PREFIX, annotation.getName(), c.getName(),
                        annotation.getSimpleName());
            }
        }
        logger.debug("Found [{}] registered @{} methods", methods.size(), annotation.getSimpleName());
        return methods;
    }

    private static Set<Class<?>> load(String name) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) {
            cl = ServiceTypes.class.getClassLoader();
        }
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
        Set<Class<?>> classes = new LinkedHashSet<>();
        for (String className : classNames) {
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
