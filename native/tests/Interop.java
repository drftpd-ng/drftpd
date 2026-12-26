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
import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import org.drftpd.common.network.AsyncCommand;
import org.drftpd.common.network.AsyncCommandArgument;

/**
 * The Java half of the check that the C++ slave and the Java master understand each other. "print FILE" reads the
 * messages of the C++ slave with the real classes and prints them, "write FILE NAMES" writes commands of the master
 * and names in the order of String.CASE_INSENSITIVE_ORDER.
 */
public class Interop {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("print")) {
            StringBuilder text = new StringBuilder();
            try (ObjectInputStream in = new ObjectInputStream(
                    new BufferedInputStream(new FileInputStream(args[1])))) {
                while (true) {
                    text.append(print(in.readObject(), 0)).append('\n');
                }
            } catch (EOFException e) {
                // the end of the messages
            }
            Files.writeString(Path.of(args[2]), text);
        } else {
            write(args[1], args[2]);
        }
    }

    private static String print(Object o, int depth) throws IllegalAccessException {
        if (o == null || o instanceof String || o instanceof Number || o instanceof Boolean || o instanceof Enum<?>) {
            return String.valueOf(o);
        }
        if (o instanceof byte[] bytes) {
            return bytes.length + " bytes " + HexFormat.of().formatHex(bytes);
        }
        if (o instanceof Throwable t) {
            return t.getClass().getName() + "(" + t.getMessage() + ", " + t.getStackTrace().length + " frames, "
                    + t.getCause() + ")";
        }
        StringBuilder b = new StringBuilder();
        if (o instanceof Collection<?> c) {
            for (Object item : c) {
                b.append(b.isEmpty() ? "" : ", ").append(print(item, depth + 1));
            }
            return "[" + b + "]";
        }
        if (o instanceof String[] texts) {
            return "String" + java.util.Arrays.toString(texts);
        }
        if (o instanceof HashMap<?, ?> m) {
            return "HashMap" + new TreeMap<>(m);
        }
        if (o instanceof Map<?, ?> m) {
            // get() also proves that the comparator of the map works
            for (Object key : m.keySet()) {
                b.append(b.isEmpty() ? "" : ", ").append(key).append('=')
                        .append(m.get(key.toString().toUpperCase(java.util.Locale.ROOT)));
            }
            return o.getClass().getSimpleName() + "{" + b + "}";
        }
        for (Class<?> c = o.getClass(); c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    b.append(b.isEmpty() ? "" : ", ").append(f.getName()).append('=').append(print(f.get(o), depth + 1));
                }
            }
        }
        return o.getClass().getSimpleName() + "(" + b + ")";
    }

    private static void write(String file, String names) throws Exception {
        try (ObjectOutputStream out = new ObjectOutputStream(new FileOutputStream(file))) {
            send(out, Collections.unmodifiableList(new ArrayList<>(List.of("BasicProtocol", "ZipscriptProtocol"))));
            send(out, null);
            send(out, new AsyncCommand("00", "ping"));
            send(out, new AsyncCommandArgument("01", "delete", "/a \uD801\uDC00 \u00e9"));
            String big = "x".repeat(70000);
            for (int i = 0; i < 1000; i++) {
                send(out, new AsyncCommandArgument("02", "receive", new String[]{"" + i, big, "receive"}));
            }
        }

        // every character alone, and random names; the first letter tells if it equals the one before it
        List<String> list = new ArrayList<>();
        for (int c = 0x20; c <= 0xFFFF; c++) {
            if (!Character.isSurrogate((char) c)) {
                list.add(String.valueOf((char) c));
            }
        }
        for (int c = 0x10000; c <= 0x1FFFF; c++) {
            list.add(Character.toString(c));
        }
        Random random = new Random(1);
        String letters = "aAbB_~[]zZ09 \u00df\u1e9e\u00e4\u00c4\u0130\u0131iIkK\u212a\uFF21\uFF41";
        for (int i = 0; i < 20000; i++) {
            StringBuilder b = new StringBuilder();
            for (int n = 1 + random.nextInt(5); n > 0; n--) {
                b.append(random.nextInt(9) == 0 ? "\uD801" + (char) (0xDC00 + random.nextInt(80))
                        : letters.charAt(random.nextInt(letters.length())));
            }
            list.add(b.toString());
        }
        list.sort(String.CASE_INSENSITIVE_ORDER);
        try (BufferedWriter out = Files.newBufferedWriter(Path.of(names), StandardCharsets.UTF_8)) {
            String previous = null;
            for (String name : list) {
                out.write(previous != null && String.CASE_INSENSITIVE_ORDER.compare(previous, name) == 0 ? '=' : '<');
                out.write(name + "\n");
                previous = name;
            }
        }
    }

    private static void send(ObjectOutputStream out, Object o) throws Exception {
        out.writeObject(o);
        out.reset();
    }
}
