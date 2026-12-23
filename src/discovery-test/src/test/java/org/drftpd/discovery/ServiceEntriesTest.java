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
import org.drftpd.common.extensibility.ServiceTypes;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the {@code META-INF/services} entries of master, slave and every plugin, which are all on
 * the class path of this module: no class without an entry, and no entry that does not work.
 */
public class ServiceEntriesTest {

    /** Every type that is looked up with {@link ServiceTypes#find(Class)}. */
    private static final List<String> POINTS = List.of(
            "org.drftpd.master.commands.list.AddListElementsInterface",
            "org.drftpd.master.permissions.ExtendedPermissions",
            "org.drftpd.common.extensibility.PluginInterface",
            "org.drftpd.master.indexation.IndexDataExtensionInterface",
            "org.drftpd.master.indexation.QueryTermExtensionInterface",
            "org.drftpd.common.protocol.AbstractIssuer",
            "org.drftpd.master.sections.conf.ConfigurableSectionInterface",
            "org.drftpd.master.slaveselection.filter.Filter",
            "org.drftpd.master.usermanager.UserResetPreHookInterface",
            "org.drftpd.master.usermanager.UserResetPostHookInterface",
            "org.drftpd.master.vfs.perms.VFSPermHandler",
            "org.drftpd.slave.diskselection.filter.DiskFilter",
            "org.drftpd.slave.protocol.AbstractHandler",
            "org.drftpd.archive.master.archivetypes.ArchiveType",
            "org.drftpd.autonuke.master.Config",
            "org.drftpd.find.master.option.OptionInterface",
            "org.drftpd.find.master.action.ActionInterface",
            "org.drftpd.links.master.LinkType",
            "org.drftpd.master.sitebot.ListenerInterface",
            "org.drftpd.master.sitebot.AbstractAnnouncer",
            "org.drftpd.traffic.master.TrafficType",
            "org.drftpd.trial.master.TrialType",
            "org.drftpd.zipscript.master.sfv.list.ZipscriptListStatusBarInterface",
            "org.drftpd.zipscript.master.zip.RescanPostProcessDirInterface");

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, ServiceEntriesTest.class.getClassLoader());
    }

    @Test
    public void everyClassIsRegistered() throws Exception {
        List<String> missing = new ArrayList<>();
        for (String point : POINTS) {
            Class<?> type = type(point);
            ServiceTypes.findUnregistered(type).forEach((name, source) ->
                    missing.add("add " + name + " to META-INF/services/" + point + " (" + source + ")"));
        }
        ServiceTypes.findUnregisteredAnnotated(CommandHook.class).forEach((name, source) ->
                missing.add("add " + name + " to META-INF/services/" + CommandHook.class.getName() + " (" + source + ")"));
        assertEquals("", String.join("\n", missing));
    }

    @Test
    public void everyEntryWorks() throws Exception {
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        for (Entry entry : entries()) {
            Set<String> usable;
            if (entry.point().equals(CommandHook.class.getName())) {
                usable = ServiceTypes.findAnnotatedMethods(CommandHook.class).stream()
                        .map(Method::getDeclaringClass).map(Class::getName).collect(Collectors.toSet());
            } else if (POINTS.contains(entry.point())) {
                usable = ServiceTypes.find(type(entry.point())).stream().map(Class::getName).collect(Collectors.toSet());
            } else {
                wrong.add("no extension point has the name of the file " + entry.point());
                continue;
            }
            checked++;
            if (!usable.contains(entry.className())) {
                wrong.add(entry.className() + " in " + entry.point() + " is ignored, see the log");
            }
        }
        assertEquals("", String.join("\n", wrong));
        assertTrue(checked > 200, "entries checked: " + checked);
    }

    private record Entry(String point, String className) {
    }

    /** The entries of every org.drftpd file in META-INF/services, whatever its name. */
    private static List<Entry> entries() throws IOException {
        List<Entry> entries = new ArrayList<>();
        for (String element : new TreeSet<>(List.of(System.getProperty("java.class.path").split(File.pathSeparator)))) {
            Path path = Path.of(element);
            Path services = path.resolve(ServiceTypes.PREFIX);
            if (Files.isDirectory(services)) {
                try (Stream<Path> files = Files.list(services)) {
                    for (Path file : files.toList()) {
                        add(entries, file.getFileName().toString(), Files.readString(file));
                    }
                }
            } else if (Files.isRegularFile(path)) {
                try (JarFile jar = new JarFile(path.toFile())) {
                    for (var file : jar.stream().filter(e -> e.getName().startsWith(ServiceTypes.PREFIX) && !e.isDirectory()).toList()) {
                        add(entries, file.getName().substring(ServiceTypes.PREFIX.length()),
                                new String(jar.getInputStream(file).readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            }
        }
        return entries;
    }

    private static void add(List<Entry> entries, String point, String content) {
        if (point.startsWith("org.drftpd.")) {
            content.lines().map(l -> l.replaceFirst("#.*", "").trim()).filter(l -> !l.isEmpty())
                    .forEach(l -> entries.add(new Entry(point, l)));
        }
    }
}
