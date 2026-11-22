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
package org.drftpd.discovery;

import org.drftpd.common.extensibility.CommandHook;
import org.junit.jupiter.api.Test;
import org.reflections.Reflections;
import org.reflections.scanners.MethodAnnotationsScanner;
import org.reflections.util.ClasspathHelper;
import org.reflections.util.ConfigurationBuilder;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Inventory of every extension point that DrFTPD discovers at runtime, run on the full
 * reactor classpath (master, slave and every plugin).
 * <p>
 * For each extension point the classes that are actually usable (concrete classes) are
 * compared with {@code expected-discovery.txt}. Abstract classes and interfaces that the
 * classpath scan also returns are written as {@code #} comments: they are never instantiated
 * and are ignored by the comparison.
 * <p>
 * The rendered inventory is written to {@code target/discovery-actual.txt}; run
 * {@link #main(String[])} to print it for any other classpath (for example a runtime
 * directory: {@code runtime/master/lib/*;runtime/master/build/*}).
 */
public class DiscoveryInventoryTest {

    /** Extension point (interface or base class) to the call site that looks it up. */
    static final Map<String, String> SUBTYPE_POINTS = new LinkedHashMap<>();

    /** Annotation used on methods, to the call site that looks it up. */
    static final Map<String, String> METHOD_POINTS = new LinkedHashMap<>();

    static {
        // core master
        SUBTYPE_POINTS.put("org.drftpd.master.commands.list.AddListElementsInterface", "master ListHandler");
        SUBTYPE_POINTS.put("org.drftpd.master.permissions.ExtendedPermissions", "master ConfigManager");
        SUBTYPE_POINTS.put("org.drftpd.common.extensibility.PluginInterface", "master GlobalContext.loadPlugins");
        SUBTYPE_POINTS.put("org.drftpd.master.indexation.IndexDataExtensionInterface", "master LuceneEngine");
        SUBTYPE_POINTS.put("org.drftpd.master.indexation.QueryTermExtensionInterface", "master LuceneEngine");
        SUBTYPE_POINTS.put("org.drftpd.common.protocol.AbstractIssuer", "master MasterProtocolCentral");
        SUBTYPE_POINTS.put("org.drftpd.master.sections.conf.ConfigurableSectionInterface", "master SectionManager");
        SUBTYPE_POINTS.put("org.drftpd.master.slaveselection.filter.Filter", "master SlaveSelectionManager");
        SUBTYPE_POINTS.put("org.drftpd.master.usermanager.UserResetPreHookInterface", "master AbstractUserManager");
        SUBTYPE_POINTS.put("org.drftpd.master.usermanager.UserResetPostHookInterface", "master AbstractUserManager");
        SUBTYPE_POINTS.put("org.drftpd.master.vfs.perms.VFSPermHandler", "master VFSPermissions");
        // core slave
        SUBTYPE_POINTS.put("org.drftpd.slave.diskselection.filter.DiskFilter", "slave DiskSelectionFilter");
        SUBTYPE_POINTS.put("org.drftpd.slave.protocol.AbstractHandler", "slave SlaveProtocolCentral");
        // plugins
        SUBTYPE_POINTS.put("org.drftpd.archive.master.archivetypes.ArchiveType", "archive Archive");
        SUBTYPE_POINTS.put("org.drftpd.autonuke.master.Config", "autonuke AutoNukeManager");
        SUBTYPE_POINTS.put("org.drftpd.find.master.option.OptionInterface", "find Find");
        SUBTYPE_POINTS.put("org.drftpd.find.master.action.ActionInterface", "find Find");
        SUBTYPE_POINTS.put("org.drftpd.links.master.LinkType", "links LinkManager");
        SUBTYPE_POINTS.put("org.drftpd.master.sitebot.ListenerInterface", "sitebot SiteBot");
        SUBTYPE_POINTS.put("org.drftpd.master.sitebot.AbstractAnnouncer", "sitebot SiteBot");
        SUBTYPE_POINTS.put("org.drftpd.traffic.master.TrafficType", "traffic TrafficManager");
        SUBTYPE_POINTS.put("org.drftpd.trial.master.TrialType", "trial TrialManager");
        SUBTYPE_POINTS.put("org.drftpd.zipscript.master.sfv.list.ZipscriptListStatusBarInterface", "zipscript ZipscriptList");
        SUBTYPE_POINTS.put("org.drftpd.zipscript.master.zip.RescanPostProcessDirInterface", "zipscript ZipscriptCommands");

        METHOD_POINTS.put(CommandHook.class.getName(), "master GlobalContext (command hooks)");
    }

    // ---------------------------------------------------------------------------------------
    // Discovery, exactly as the call sites do it today.
    // ---------------------------------------------------------------------------------------

    static Set<Class<?>> discoverSubTypes(Class<?> point) {
        return new Reflections("org.drftpd").getSubTypesOf(point).stream()
                .map(c -> (Class<?>) c).collect(Collectors.toSet());
    }

    static Set<Method> discoverMethods(Class<? extends java.lang.annotation.Annotation> annotation) {
        Reflections reflections = new Reflections(new ConfigurationBuilder()
                .setUrls(ClasspathHelper.forPackage("org.drftpd"))
                .setScanners(new MethodAnnotationsScanner()));
        return reflections.getMethodsAnnotatedWith(annotation);
    }

    // ---------------------------------------------------------------------------------------

    static boolean isConcrete(Class<?> c) {
        return !c.isInterface() && !Modifier.isAbstract(c.getModifiers());
    }

    static String describe(Method m) {
        String params = Arrays.stream(m.getParameterTypes()).map(Class::getSimpleName).collect(Collectors.joining(","));
        return m.getDeclaringClass().getName() + "#" + m.getName() + "(" + params + ")";
    }

    static Class<?> load(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException | NoClassDefFoundError e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static String render() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Extension points discovered on the full reactor classpath.\n");
        sb.append("# '#' lines are informational and ignored by the comparison.\n");
        for (Map.Entry<String, String> point : SUBTYPE_POINTS.entrySet()) {
            Class<?> type = load(point.getKey());
            if (type == null) {
                sb.append("\n# [").append(point.getKey()).append("] not on this classpath\n");
                continue;
            }
            Set<Class<?>> found = discoverSubTypes(type);
            Set<String> concrete = new TreeSet<>();
            Set<String> skipped = new TreeSet<>();
            for (Class<?> c : found) {
                (isConcrete(c) ? concrete : skipped).add(c.getName());
            }
            sb.append('\n').append("# ").append(point.getValue()).append('\n');
            sb.append('[').append(point.getKey()).append("]\n");
            for (String name : concrete) {
                sb.append(name).append('\n');
            }
            for (String name : skipped) {
                sb.append("# not instantiable (abstract/interface): ").append(name).append('\n');
            }
        }
        for (Map.Entry<String, String> point : METHOD_POINTS.entrySet()) {
            Class<? extends java.lang.annotation.Annotation> annotation =
                    (Class<? extends java.lang.annotation.Annotation>) load(point.getKey());
            if (annotation == null) {
                sb.append("\n# [@").append(point.getKey()).append("] not on this classpath\n");
                continue;
            }
            Set<String> methods = discoverMethods(annotation).stream()
                    .map(DiscoveryInventoryTest::describe).collect(Collectors.toCollection(TreeSet::new));
            sb.append('\n').append("# ").append(point.getValue()).append('\n');
            sb.append("[@").append(point.getKey()).append("]\n");
            for (String m : methods) {
                sb.append(m).append('\n');
            }
        }
        return sb.toString();
    }

    /** Keeps only the non-comment, non-blank lines: section headers and class/method names. */
    static List<String> significant(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R")) {
            String l = line.trim();
            if (!l.isEmpty() && !l.startsWith("#")) {
                out.add(l);
            }
        }
        return out;
    }

    @Test
    public void discoveredSetsMatchInventory() throws Exception {
        String actual = render();
        Path out = Paths.get("target", "discovery-actual.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, actual.getBytes(StandardCharsets.UTF_8));

        String expected;
        try (InputStream in = Objects.requireNonNull(
                getClass().getResourceAsStream("/expected-discovery.txt"), "expected-discovery.txt missing")) {
            expected = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(String.join("\n", significant(expected)), String.join("\n", significant(actual)),
                "Discovered extension points differ from expected-discovery.txt, see " + out.toAbsolutePath());
    }

    public static void main(String[] args) {
        System.out.print(render());
    }
}
