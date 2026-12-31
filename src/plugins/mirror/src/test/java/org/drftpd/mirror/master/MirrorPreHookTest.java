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
package org.drftpd.mirror.master;

import org.drftpd.jobs.master.Job;
import org.drftpd.jobs.master.JobComparator;
import org.drftpd.jobs.master.JobManager;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.sections.SectionInterface;
import org.drftpd.master.sections.SectionManagerInterface;
import org.drftpd.master.network.Session;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.TreeSet;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * SITE PRE &lt;release&gt; &lt;section&gt; stops the queued mirror jobs of that release, and only of that release.
 */
public class MirrorPreHookTest {

    private static final Path CONF = Path.of("config", "plugins", "mirror.conf");

    private static MirrorHooks _hooks;
    private static JobManager _jobs;

    @BeforeAll
    static void setUp() throws IOException {
        Files.createDirectories(CONF.getParent());
        Files.writeString(CONF, "");
        new TestContext();
        _jobs = new JobManager();
        _hooks = new MirrorHooks() {
            @Override
            public JobManager getJobManager() {
                return _jobs;
            }
        };
    }

    @AfterAll
    static void tearDown() throws IOException {
        Files.deleteIfExists(CONF);
    }

    private static Session session() {
        return new Session() {
            @Override
            public User getUserNull(String user) {
                return null;
            }

            @Override
            public boolean isSecure() {
                return false;
            }

            @Override
            public void printOutput(Object o) {
            }

            @Override
            public void printOutput(int code, Object o) {
            }
        };
    }

    /** Queues a job for each file, runs the hook and returns the files whose job is still queued. */
    private static List<String> pre(String argument, String currentDirectory, String... files) throws Exception {
        TreeSet<Job> queue = new TreeSet<>(new JobComparator());
        for (String file : files) {
            queue.add(new Job(new FileHandle(file), List.of("slave1"), 3, 1));
        }
        Field field = JobManager.class.getDeclaredField("_queuedJobSet");
        field.setAccessible(true);
        field.set(_jobs, queue);

        _hooks.doPREPreHook(new CommandRequest("SITE PRE", argument, new DirectoryHandle(currentDirectory), "op",
                session(), new Properties()));

        List<String> left = new ArrayList<>();
        for (Job job : queue) {
            left.add(job.getFile().getPath());
        }
        return left;
    }

    @Test
    void theReleaseIsTheFirstArgument() throws Exception {
        assertEquals(List.of("/PRE/Other/a.rar"), pre("Rel-GRP APPS", "/PRE",
                "/PRE/Rel-GRP/a.rar", "/PRE/Rel-GRP/b.rar", "/PRE/Rel-GRP/CD1/c.rar", "/PRE/Other/a.rar"));
    }

    @Test
    void aReleaseWithALongerNameKeepsItsJobs() throws Exception {
        assertEquals(List.of("/PRE/Rel2/a.rar", "/PRE/Rel.nfo"), pre("Rel APPS", "/PRE",
                "/PRE/Rel/a.rar", "/PRE/Rel2/a.rar", "/PRE/Rel.nfo"));
    }

    @Test
    void caseIsIgnoredAndAFullPathWorks() throws Exception {
        assertEquals(List.of(), pre("/pre/rel/ apps", "/", "/PRE/Rel/a.rar"));
        assertEquals(List.of(), pre("rel APPS", "/PRE", "/PRE/REL/a.rar"));
    }

    @Test
    void anUnknownSectionStopsNothing() throws Exception {
        assertEquals(List.of("/PRE/Rel/a.rar"), pre("Rel NOPE", "/PRE", "/PRE/Rel/a.rar"));
    }

    private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> answer.apply(method.getName(), args)));
    }

    private static class TestContext extends GlobalContext {
        TestContext() {
            _gctx = this;
            _sectionManager = proxy(SectionManagerInterface.class, (name, args) -> {
                String section = args[0].toString().equalsIgnoreCase("APPS") ? "APPS" : "";
                // like SectionManager: an unknown name gives the root section, with an empty name
                return proxy(SectionInterface.class, (method, unused) -> section);
            });
        }
    }
}
