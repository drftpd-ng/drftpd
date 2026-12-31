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

import com.cedarsoftware.io.ClassFactory;
import com.cedarsoftware.io.JsonClassWriter;
import com.cedarsoftware.io.JsonGenerator;
import com.cedarsoftware.io.JsonIo;
import com.cedarsoftware.io.JsonIoException;
import com.cedarsoftware.io.JsonObject;
import com.cedarsoftware.io.ReadOptions;
import com.cedarsoftware.io.ReadOptionsBuilder;
import com.cedarsoftware.io.Resolver;
import com.cedarsoftware.io.WriteOptions;
import com.cedarsoftware.io.WriteOptionsBuilder;
import com.cedarsoftware.io.WriterContext;
import com.cedarsoftware.io.Writers;
import com.cedarsoftware.util.ClassUtilities;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.drftpd.common.dynamicdata.Key;
import org.drftpd.common.dynamicdata.KeyedMap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reads and writes the json files of the master: users, groups, slaves, the nuke log and the VFS inodes.
 * <p>
 * The files are object graphs with their classes ({@literal @type}), written as json-io 4.14 wrote them, so the files
 * of older versions read the same and the ones written here can still be read by them.
 * <p>
 * A file names the classes to create, so only DrFTPD's own classes and the JDK and library types they hold can be
 * created from one. Any other class named in a file is read as a map, as a class that is not installed (the data of a
 * removed plugin) always was: the file still loads, nothing of that class is created. A WARN names each such class
 * once.
 * <p>
 * The allowed classes are all of org.drftpd.*, not only the packages that hold stored data: the data classes are spread
 * over the core and the plugins (vfs, usermanager, slave.protocol, common.util, zipscript.common.sfv, imdb.common,
 * request.master.metadata, ...), the owners of the stored keys are command and event classes
 * (commands.usermanagement.UserManagement, zipscript.master.sfv.SFVAnnouncer, ...), and third party plugins use their
 * own packages under org.drftpd. A narrower list would read the data of any package it misses as maps, which the code
 * then cannot use: the misread data this class must prevent.
 * <p>
 * Creating an object of an allowed class runs code of that class: loading it runs its static initializer, and json-io
 * may call one of its constructors (the one without arguments, or one with a single argument, then with a value from
 * the file) before it sets the fields. Setters are not called.
 */
public final class JsonData {

    private static final Logger logger = LogManager.getLogger(JsonData.class);

    /** Classes outside org.drftpd. that the stored objects hold */
    private static final Set<String> ALLOWED_CLASSES = Set.of(
            "java.lang.Object", "java.lang.String", "java.lang.Boolean", "java.lang.Character", "java.lang.Byte",
            "java.lang.Short", "java.lang.Integer", "java.lang.Long", "java.lang.Float", "java.lang.Double",
            "java.math.BigInteger", "java.math.BigDecimal", "java.util.Date",
            "java.util.ArrayList", "java.util.LinkedList", "java.util.Vector", "java.util.ArrayDeque",
            "java.util.HashSet", "java.util.LinkedHashSet", "java.util.TreeSet",
            "java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap", "java.util.Hashtable",
            "java.util.Properties",
            "java.util.concurrent.ConcurrentHashMap", "java.util.concurrent.ConcurrentSkipListMap",
            "java.util.concurrent.ConcurrentSkipListSet", "java.util.concurrent.ConcurrentLinkedDeque",
            "java.util.concurrent.ConcurrentLinkedQueue", "java.util.concurrent.CopyOnWriteArrayList",
            "java.util.concurrent.CopyOnWriteArraySet", "java.util.concurrent.LinkedBlockingDeque",
            "java.util.concurrent.LinkedBlockingQueue",
            "java.util.concurrent.atomic.AtomicInteger", "java.util.concurrent.atomic.AtomicLong",
            "java.util.concurrent.atomic.AtomicBoolean",
            "org.apache.commons.collections4.map.LRUMap");

    private static final String ALLOWED_PACKAGE = "org.drftpd.";

    /** The refused classes already logged */
    private static final Set<String> REFUSED = ConcurrentHashMap.newKeySet();

    /**
     * Loads the classes json-io creates from a file: refuses every class that is not allowed, which json-io then reads
     * as a map (failOnUnknownType(false)).
     */
    private static final ClassLoader ALLOWED_CLASS_LOADER = new ClassLoader(JsonData.class.getClassLoader()) {
        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!isAllowed(name)) {
                if (REFUSED.add(name)) {
                    logger.warn("class {} is not allowed in DrFTPD data files, read as a map; its type is lost on the"
                            + " next write", name);
                }
                throw new ClassNotFoundException(name + " is not allowed in a DrFTPD json file");
            }
            return super.loadClass(name, resolve);
        }
    };

    private static final ReadOptions READ_OPTIONS = new ReadOptionsBuilder()
            .classLoader(ALLOWED_CLASS_LOADER)
            // A class that is not there (removed plugin) or not allowed is read as a map, as json-io 4.14 did
            .failOnUnknownType(false)
            // The owner of a Key is a class name: one that is not there (removed plugin) or not allowed reads as
            // LinkedHashMap, as json-io 4.14 read it, instead of failing the whole file
            .addClassFactory(Key.class, new KeyFactory())
            // Fields are set directly, setters are not called. Static initializers and constructors of the allowed
            // classes can still run, see the class comment
            .useSetters(false)
            .closeStream(false)
            .build();

    private static final WriteOptions WRITE_OPTIONS = new WriteOptionsBuilder()
            // @type on every object: json-io 4.14 (DrFTPD 4.x) needs it on the elements of a List<X> or Map<K, X>,
            // which newer json-io leaves off where the generic type gives the class
            .showTypeInfoAlways()
            .prettyPrint(true)
            .longDateFormat()
            // Class names as json-io 4.14 wrote them: full names, with only the aliases it knows
            .removeAliasTypeNamesMatching("*")
            .aliasTypeName(Integer.class, "int")
            .aliasTypeName(Long.class, "long")
            .aliasTypeName(Short.class, "short")
            .aliasTypeName(Byte.class, "byte")
            .aliasTypeName(Character.class, "char")
            .aliasTypeName(Float.class, "float")
            .aliasTypeName(Double.class, "double")
            .aliasTypeName(Boolean.class, "boolean")
            .aliasTypeName(String.class, "string")
            .aliasTypeName(Class.class, "class")
            .aliasTypeName(Date.class, "date")
            .addCustomWrittenClass(Date.class, new LegacyDateWriter())
            .addCustomWrittenClass(AtomicInteger.class, new LegacyAtomicIntegerWriter())
            .addCustomWrittenClass(Key.class, new KeyWriter())
            .shortMetaKeys(false)
            .useGetters(false)
            .closeStream(false)
            .build();

    private JsonData() {
    }

    /** A Date as json-io 4.14 wrote it: {"@type":"date","value":millis} */
    private static final class LegacyDateWriter extends Writers.DateAsLongWriter {
        @Override
        public void write(Object obj, boolean showType, JsonGenerator gen, WriterContext context) throws IOException {
            if (showType) {
                gen.writeFieldName("value");
            }
            gen.writeNumber(((Date) obj).getTime());
        }
    }

    /** A Key as json-io 4.14 wrote it: its owner as a class name, {"_key":"name","_owner":"org.drftpd..."} */
    private static final class KeyWriter implements JsonClassWriter<Key<?>> {
        @Override
        public void write(Key<?> key, boolean showType, JsonGenerator gen, WriterContext context) throws IOException {
            if (!showType) {
                gen.writeStringField("@type", Key.class.getName());
            }
            gen.writeStringField("_key", key.getKey());
            gen.writeStringField("_owner", key.getOwner().getName());
        }
    }

    /**
     * An AtomicInteger as json-io 4.14 wrote it, always with its class: {"@type":"java.util...AtomicInteger","value":n}.
     * json-io 4.14 reads a bare number in a Map&lt;String, AtomicInteger&gt; (the slave reference counts) as a Long.
     */
    private static final class LegacyAtomicIntegerWriter implements JsonClassWriter<AtomicInteger> {
        @Override
        public void write(AtomicInteger o, boolean showType, JsonGenerator gen, WriterContext context) throws IOException {
            if (!showType) {
                gen.writeStringField("@type", AtomicInteger.class.getName());
            }
            gen.writeNumberField("value", o.get());
        }
    }

    static boolean isAllowed(String name) {
        // arrays: the class of their elements decides
        String element = name;
        while (element.startsWith("[")) {
            element = element.substring(1);
        }
        if (element.startsWith("L") && element.endsWith(";")) {
            element = element.substring(1, element.length() - 1);
        } else if (element.length() == 1 && !element.equals(name)) {
            return true; // array of primitives
        }
        return element.startsWith(ALLOWED_PACKAGE) || ALLOWED_CLASSES.contains(element);
    }

    private static final class KeyFactory implements ClassFactory {
        @Override
        public Object newInstance(Class<?> c, JsonObject jObj, Resolver resolver) {
            Object owner = jObj.get("_owner");
            Class<?> ownerClass = owner instanceof Class<?> oc ? oc : null;
            if (owner instanceof String name) {
                ownerClass = ClassUtilities.forName(name.trim(), ALLOWED_CLASS_LOADER);
            }
            return new Key<>(ownerClass != null ? ownerClass : LinkedHashMap.class, (String) jObj.get("_key"));
        }

        @Override
        public boolean isObjectFinal() {
            return true;
        }
    }

    /**
     * Reads the object graph of a json file.
     *
     * @throws JsonIoException if the json cannot be read
     */
    public static <T> T read(InputStream in, Class<T> type) {
        return JsonIo.toJava(in, READ_OPTIONS).asClass(type);
    }

    /**
     * Writes the object graph to {@code out}. The json is made first: if that fails nothing is written, so a
     * {@link SafeFileOutputStream} keeps the previous file.
     *
     * @param data the maps of the object that other threads can change. They are locked while the json is made, not
     *             while it is written to {@code out}: a key added meanwhile would stop the write
     * @throws JsonIoException if the object cannot be written as json
     */
    public static void write(OutputStream out, Object object, KeyedMap<?, ?>... data) throws IOException {
        ByteArrayOutputStream json = new ByteArrayOutputStream(4096);
        toJson(json, object, data, 0);
        json.writeTo(out);
    }

    private static void toJson(ByteArrayOutputStream json, Object object, KeyedMap<?, ?>[] data, int locked)
            throws IOException {
        if (locked < data.length) {
            KeyedMap<?, ?> map = data[locked];
            // a file can have null for a map
            synchronized (map != null ? map : json) {
                toJson(json, object, data, locked + 1);
            }
            return;
        }
        JsonIo.toJson(json, object, WRITE_OPTIONS);
    }
}
