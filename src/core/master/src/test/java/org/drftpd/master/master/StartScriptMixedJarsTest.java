/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or modify it under the terms of the GNU General
 * Public License as published by the Free Software Foundation; either version 2 of the License, or (at
 * your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the
 * implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public
 * License for more details.
 *
 * You should have received a copy of the GNU General Public License along with DrFTPD; if not, write to
 * the Free Software Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA 02110-1301, USA.
 */
package org.drftpd.master.master;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the real start scripts (.bat on Windows, .sh elsewhere) in a directory with empty jars. When the
 * scripts accept the jars they start java, which then fails: the main class is not there.
 */
public class StartScriptMixedJarsTest {

    private static final boolean WINDOWS = File.separatorChar == '\\';
    private static final String ERROR = "lib and build hold jars of two versions";

    @TempDir
    Path tmp;

    private int exitCode;

    private String run(String role, String... jars) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("with space").resolve(role));
        String script = role + (WINDOWS ? ".bat" : ".sh");
        String text = Files.readString(Path.of("..", role, "src", "main", "resources", role, script));
        text = text.replace("\r\n", "\n");
        Files.writeString(dir.resolve(script), WINDOWS ? text.replace("\n", "\r\n") : text);
        for (String jar : jars) {
            Path p = dir.resolve(jar);
            Files.createDirectories(p.getParent());
            // an empty zip file: java skips it
            Files.write(p, new byte[]{'P', 'K', 5, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        }
        ProcessBuilder pb = WINDOWS ? new ProcessBuilder("cmd.exe", "/c", ".\\" + script, "nopause")
                : new ProcessBuilder("sh", script);
        pb.environment().put("JAVA_HOME", System.getProperty("java.home"));
        pb.environment().put("DRFTPD_JVM_OPTS", "-Xmx32M");
        Path out = tmp.resolve("out.txt");
        Process p = pb.directory(dir.toFile()).redirectErrorStream(true).redirectOutput(out.toFile()).start();
        p.getOutputStream().close();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "script still running");
        exitCode = p.exitValue();
        return read(out);
    }

    private static String read(Path out) throws IOException {
        return Files.readString(out, StandardCharsets.ISO_8859_1).replace('\\', '/');
    }

    private void assertRefused(String out, String... files) {
        assertTrue(out.contains(ERROR), out);
        assertEquals(1, exitCode, out);
        assertFalse(out.contains("ClassNotFoundException"), "java was started: " + out);
        for (String f : files) {
            assertTrue(out.contains("  " + f), f + " missing in: " + out);
        }
    }

    private void assertStarted(String out) {
        assertFalse(out.contains(ERROR), out);
        assertTrue(out.contains("ClassNotFoundException"), "java was not started: " + out);
    }

    private void copiedOverOldVersion(String role) throws Exception {
        String out = run(role, "lib/drftpd-common-4.0.14.jar", "lib/drftpd-common-5.0.0.jar",
                "build/drftpd-" + role + "-4.0.14.jar", "build/drftpd-" + role + "-5.0.0.jar",
                "lib/commons-io-2.22.0.jar");
        assertRefused(out, "lib/drftpd-common-4.0.14.jar", "lib/drftpd-common-5.0.0.jar",
                "build/drftpd-" + role + "-4.0.14.jar", "build/drftpd-" + role + "-5.0.0.jar");
        assertFalse(out.contains("commons-io"), out);
    }

    @Test
    public void testMasterCopiedOverOldVersion() throws Exception {
        copiedOverOldVersion("master");
    }

    @Test
    public void testSlaveCopiedOverOldVersion() throws Exception {
        copiedOverOldVersion("slave");
    }

    private void partLeftBehind(String... mixed) throws Exception {
        String out = run("master", "lib/drftpd-common-5.0.0.jar", mixed[0], mixed[1]);
        assertRefused(out, mixed);
        assertFalse(out.contains("drftpd-common"), out);
    }

    @Test
    public void testOldLuceneLeftBehind() throws Exception {
        partLeftBehind("lib/lucene-core-3.6.2.jar", "lib/lucene-core-10.6.0.jar");
    }

    @Test
    public void testOldJsonIoLeftBehind() throws Exception {
        partLeftBehind("lib/json-io-4.14.2.jar", "lib/json-io-4.119.0.jar");
    }

    @Test
    public void testOldPluginLeftBehind() throws Exception {
        partLeftBehind("build/drftpd-imdb-master-4.0.14-SNAPSHOT.jar", "build/drftpd-imdb-master-5.0.0-beta1.jar");
    }

    @Test
    public void testOldJarInTheOtherDirectory() throws Exception {
        partLeftBehind("lib/drftpd-slave-4.0.14.jar", "build/drftpd-slave-5.0.0.jar");
    }

    /** What a clean build holds, with a plugin of the site and a library in two versions. */
    private void cleanInstall(String role) throws Exception {
        assertStarted(run(role, "lib/drftpd-common-5.0.0-SNAPSHOT.jar", "lib/drftpd-slave-5.0.0-SNAPSHOT.jar",
                "build/drftpd-slave-5.0.0-SNAPSHOT.jar", "build/drftpd-imdb-common-5.0.0-SNAPSHOT.jar",
                "build/drftpd-imdb-master-5.0.0-SNAPSHOT.jar", "build/drftpd-mysite-1.2.jar", "build/myplugin.jar",
                "lib/lucene-core-10.6.0.jar", "lib/json-io-4.119.0.jar", "lib/jspecify-1.0.0.jar",
                "lib/jspecify-1.0.1.jar"));
    }

    @Test
    public void testCleanMasterStarts() throws Exception {
        cleanInstall("master");
    }

    @Test
    public void testCleanSlaveStarts() throws Exception {
        cleanInstall("slave");
    }
}
