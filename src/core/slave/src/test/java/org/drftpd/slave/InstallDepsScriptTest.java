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
package org.drftpd.slave;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * install-deps.sh and install-deps.bat with a PATH that holds only fake package managers. They write down how they
 * were started, nothing is ever installed.
 */
public class InstallDepsScriptTest {

    private static final String WORKING = "echo 'MediaInfo Command line, '; echo 'MediaInfoLib - v26.05'";

    @TempDir
    Path _tmp;

    private Path _bin;
    private Path _slave;
    private Path _started;
    private int _exitCode;

    @BeforeEach
    public void setUp() throws Exception {
        _bin = Files.createDirectory(_tmp.resolve("bin"));
        _slave = Files.createDirectories(_tmp.resolve("my slave"));
        _started = _tmp.resolve("started.txt");
    }

    // ---- install-deps.sh

    private static String sh() {
        for (String dir : System.getenv("PATH").split(File.pathSeparator)) {
            for (String name : List.of("sh", "sh.exe")) {
                File file = new File(dir, name);
                if (file.isFile()) {
                    return file.getPath();
                }
            }
        }
        return null;
    }

    private void fake(String name, String body) throws IOException {
        Path file = Files.writeString(_bin.resolve(name), "#!/bin/sh\n" + body + "\n");
        assertTrue(file.toFile().setExecutable(true));
    }

    private void manager(String name) throws IOException {
        fake(name, "echo \"" + name + " $*\" >> \"$STARTED\"");
    }

    private void prepareSh(int userId) throws Exception {
        String sh = sh();
        assumeTrue(sh != null, "no sh on this machine");
        for (String tool : List.of("sed", "grep", "dirname", "cat", "find", "mkdir", "rm", "date", "head", "sh")) {
            Process p = new ProcessBuilder(sh, "-c", "command -v " + tool).start();
            String real = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            fake(tool, "exec '" + real + "' \"$@\"");
        }
        fake("id", "echo " + userId);
        fake("uname", "echo Linux");
    }

    private String runSh(String answer, String... options) throws Exception {
        String script = Files.readString(Path.of("src/main/resources/slave/install-deps.sh")).replace("\r\n", "\n");
        Files.writeString(_slave.resolve("install-deps.sh"), script);
        String[] command = new String[options.length + 2];
        command[0] = sh();
        command[1] = "install-deps.sh";
        System.arraycopy(options, 0, command, 2, options.length);
        return run(answer, new ProcessBuilder(command), _bin.toString());
    }

    private String run(String answer, ProcessBuilder builder, String path) throws Exception {
        Map<String, String> env = builder.environment();
        env.keySet().removeIf(name -> name.equalsIgnoreCase("PATH"));
        env.put("PATH", path);
        env.put("STARTED", _started.toString());
        Path out = _tmp.resolve("out.txt");
        Process p = builder.directory(_slave.toFile()).redirectErrorStream(true).redirectOutput(out.toFile()).start();
        p.getOutputStream().write(answer.getBytes(StandardCharsets.US_ASCII));
        p.getOutputStream().close();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "script still running");
        _exitCode = p.exitValue();
        return Files.readString(out, StandardCharsets.ISO_8859_1);
    }

    private String started() throws IOException {
        return Files.exists(_started) ? Files.readString(_started).trim() : "";
    }

    @Test
    public void dryRunShowsTheCommandOfEachPackageManager() throws Exception {
        prepareSh(0);
        // one after the other: each one is preferred to those before it
        String[][] managers = {
                {"brew", "brew install media-info", "brew install media-info"},
                {"apk", "apk add mediainfo", "apk add mediainfo"},
                {"pacman", "pacman -S --needed mediainfo", "pacman -S --needed --noconfirm mediainfo"},
                {"zypper", "zypper install mediainfo", "zypper --non-interactive install mediainfo"},
                {"yum", "yum install mediainfo", "yum install -y mediainfo"},
                {"dnf", "dnf install mediainfo", "dnf install -y mediainfo"},
                {"apt-get", "apt-get install mediainfo", "apt-get install -y mediainfo"}};
        for (String[] m : managers) {
            manager(m[0]);
            String out = runSh("", "--dry-run");
            assertTrue(out.contains("\n  " + m[1] + "\n"), out);
            assertEquals(m[0].endsWith("m") || m[0].equals("dnf"), out.contains("EPEL"), out);
            assertEquals(0, _exitCode, out);
            out = runSh("", "--yes", "--dry-run");
            assertTrue(out.contains("\n  " + m[2] + "\n"), out);
            assertEquals("", started(), "a dry run starts nothing");
        }
    }

    @Test
    public void pkgIsOnlyUsedOnFreeBsd() throws Exception {
        prepareSh(0);
        manager("pkg");
        assertTrue(runSh("", "--dry-run").contains("no known package manager found"));
        assertEquals(1, _exitCode);
        fake("uname", "echo FreeBSD");
        assertTrue(runSh("", "--dry-run", "-y").contains("\n  pkg install -y mediainfo\n"));
    }

    @Test
    public void withoutAPackageManagerTheAdminIsToldWhatToDo() throws Exception {
        prepareSh(0);
        String out = runSh("");
        assertTrue(out.contains("ERROR: no known package manager found"), out);
        assertTrue(out.contains("https://mediaarea.net/en/MediaInfo"), out);
        assertTrue(out.contains("mediainfo.path"), out);
        assertEquals(1, _exitCode);
    }

    @Test
    public void nothingIsDoneWhenItWorks() throws Exception {
        prepareSh(0);
        manager("apt-get");
        fake("mediainfo", WORKING);
        String out = runSh("", "--yes");
        assertTrue(out.contains("MediaInfo v26.05 works already"), out);
        assertEquals(0, _exitCode);
        assertEquals("", started());
        fake("mediainfo", "exit 1");
        assertTrue(runSh("", "--dry-run").contains("apt-get install mediainfo"), "one that does not work");
    }

    @Test
    public void nothingIsInstalledWithoutAYes() throws Exception {
        prepareSh(0);
        manager("apt-get");
        for (String answer : List.of("", "\n", "n\n", "what\n")) {
            String out = runSh(answer);
            assertTrue(out.contains("Run it now? [y/N]"), out);
            assertTrue(out.contains("Nothing was installed."), out);
            assertEquals(1, _exitCode);
        }
        assertEquals("", started());
    }

    @Test
    public void installsAfterAYes() throws Exception {
        prepareSh(0);
        fake("apt-get", "echo \"apt-get $*\" >> \"$STARTED\"\ncat > '" + _bin.resolve("mediainfo").toString().replace('\\', '/')
                + "' <<'EOF'\n#!/bin/sh\n" + WORKING + "\nEOF\n" + chmod());
        String out = runSh("y\n");
        assertEquals("apt-get install mediainfo", started());
        assertTrue(out.contains("MediaInfo v26.05 works: "), out);
        assertEquals(0, _exitCode, out);
    }

    /** The absolute path, because the PATH of the script holds nothing but the fakes. */
    private static String chmod() {
        return "/bin/chmod +x \"${0%/*}/mediainfo\"";
    }

    @Test
    public void aFailedInstallationIsReported() throws Exception {
        prepareSh(0);
        fake("apt-get", "echo \"apt-get $*\" >> \"$STARTED\"\nexit 100");
        String out = runSh("y\n");
        assertEquals("apt-get install mediainfo", started(), "no more than what was asked for");
        out = runSh("", "--yes");
        assertTrue(out.contains("ERROR: the command failed"), out);
        assertEquals(1, _exitCode);
        manager("apt-get");
        out = runSh("", "--yes");
        assertTrue(out.contains("but mediainfo does not work"), out);
        assertEquals(1, _exitCode);
    }

    @Test
    public void sudoIsAnnouncedAndNeverUsedByRoot() throws Exception {
        prepareSh(1000);
        manager("apt-get");
        String out = runSh("", "--yes");
        assertTrue(out.contains("there is no sudo here. Run this as root:\n  apt-get install -y mediainfo\n"), out);
        assertEquals(1, _exitCode);
        assertEquals("", started());

        manager("sudo");
        out = runSh("", "--yes");
        assertTrue(out.contains("the command uses sudo"), out);
        assertTrue(out.contains("\n  sudo apt-get install -y mediainfo\n"), out);
        assertEquals("sudo apt-get install -y mediainfo", started());

        fake("id", "echo 0");
        assertFalse(runSh("", "--dry-run").contains("sudo"));
    }

    @Test
    public void homebrewDoesNotUseRoot() throws Exception {
        prepareSh(501);
        manager("brew");
        manager("sudo");
        runSh("", "--yes");
        assertEquals("brew install media-info", started());
        fake("id", "echo 0");
        assertTrue(runSh("", "--yes").contains("Homebrew does not run as root"));
        assertEquals(1, _exitCode);
        assertEquals("brew install media-info", started(), "not started again");
    }

    @Test
    public void theSettingOfTheSlaveIsMentioned() throws Exception {
        prepareSh(0);
        manager("apt-get");
        Path conf = Files.createDirectory(_slave.resolve("config")).resolve("slave.conf");
        Files.writeString(conf, "#mediainfo.path=/opt/x\nmediainfo.path=\n");
        assertFalse(runSh("", "--dry-run").contains("NOTE: mediainfo.path"));
        Files.writeString(conf, "mediainfo.path = /opt/x\n");
        assertTrue(runSh("", "--dry-run").contains("NOTE: mediainfo.path is set"));
    }

    @Test
    public void aWrongOptionStopsTheScript() throws Exception {
        prepareSh(0);
        manager("apt-get");
        assertTrue(runSh("", "--dryrun").contains("unknown option --dryrun"));
        assertEquals(2, _exitCode);
        assertEquals("", started());
        assertTrue(runSh("", "--help").contains("Usage:"));
        assertEquals(0, _exitCode);
    }

    @Test
    public void thePackageListsOfANewMachineAreFetched() throws Exception {
        prepareSh(1000);
        fake("sudo", "echo \"sudo $*\" >> \"$STARTED\"\n[ \"$1\" = -n ] && shift\nexec \"$@\"");
        String lists = "\"${0%/*}/lists\"";
        fake("apt-get", "if [ \"$1\" = update ]; then echo x > " + lists + "; exit 0; fi\n[ -f " + lists + " ] || exit 100");
        String out = runSh("", "--auto");
        assertTrue(out.contains("Trying again after apt-get update."), out);
        assertEquals("sudo -n apt-get install -y mediainfo\nsudo -n apt-get update\nsudo -n apt-get install -y mediainfo",
                started());
        assertFalse(out.contains("ERROR: the command failed"), out);
    }

    @Test
    public void macPortsIsOnlyUsedOnMacOs() throws Exception {
        prepareSh(0);
        manager("port");
        assertTrue(runSh("", "--dry-run").contains("no known package manager found"));
        fake("uname", "echo Darwin");
        assertTrue(runSh("", "--dry-run").contains("\n  port install mediainfo\n"));
        assertTrue(runSh("", "--dry-run", "--yes").contains("\n  port -N install mediainfo\n"));
    }

    @Test
    public void autoNeverAsksForAPassword() throws Exception {
        prepareSh(1000);
        manager("apt-get");
        manager("sudo");
        String out = runSh("", "--auto");
        assertFalse(out.contains("Run it now?"), out);
        assertEquals("sudo -n apt-get install -y mediainfo", started());
        assertEquals(1, _exitCode);
    }

    @Test
    public void autoTriesAgainADayAfterAFailure() throws Exception {
        prepareSh(0);
        manager("apt-get");
        String first = runSh("", "--auto");
        assertTrue(first.contains("but mediainfo does not work"), first);
        assertEquals("", runSh("", "--auto"), "a slave that restarts all the time");
        assertEquals("apt-get install -y mediainfo", started(), "started once");
        assertTrue(first.contains("delete logs/install-deps.failed"), first);
        Path failed = _slave.resolve("logs/install-deps.failed");
        assertTrue(failed.toFile().setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(49)));
        runSh("", "--auto");
        assertEquals("apt-get install -y mediainfo\napt-get install -y mediainfo", started());

        fake("mediainfo", WORKING);
        assertEquals("", runSh("", "--auto"), "nothing to do");
        assertEquals(0, _exitCode);
    }

    @Test
    public void autoLeavesTheSettingOfTheAdminAlone() throws Exception {
        prepareSh(0);
        manager("apt-get");
        Files.writeString(Files.createDirectory(_slave.resolve("config")).resolve("slave.conf"), "mediainfo.path=/opt/x\n");
        assertEquals("", runSh("", "--auto"));
        assertEquals("", started());
    }

    /** slave.sh with a java that ends at once */
    @Test
    public void theSlaveInstallsOnlyWithTheSetting() throws Exception {
        prepareSh(0);
        manager("apt-get");
        fake("java", "echo 'openjdk version \"25.0.5\"' >&2");
        for (String name : List.of("slave.sh", "install-deps.sh")) {
            Files.writeString(_slave.resolve(name),
                    Files.readString(Path.of("src/main/resources/slave", name)).replace("\r\n", "\n"));
        }
        Path conf = Files.createDirectory(_slave.resolve("config")).resolve("slave.conf");
        Path log = _slave.resolve("logs/install-deps.log");
        for (String off : List.of("", "#deps.install=true\n", "deps.install=false\n")) {
            Files.writeString(conf, off);
            runSlave();
            assertFalse(Files.exists(log), off);
        }
        Files.writeString(conf, "slave.name=x\r\ndeps.install = true\r\n");
        runSlave();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!(Files.exists(log) && Files.readString(log).contains("mediainfo does not work"))) {
            assertTrue(System.nanoTime() < end, "not installed in the background");
            Thread.sleep(50);
        }
        assertEquals("apt-get install -y mediainfo", started());
    }

    private void runSlave() throws Exception {
        ProcessBuilder builder = new ProcessBuilder(sh(), "slave.sh");
        builder.environment().remove("JAVA_HOME");
        String out = run("", builder, _bin.toString());
        assertEquals(0, _exitCode, out);
    }

    // ---- install-deps.bat

    private String runBat(String answer, String... options) throws Exception {
        String script = Files.readString(Path.of("src/main/resources/slave/install-deps.bat")).replace("\r\n", "\n");
        Files.writeString(_slave.resolve("install-deps.bat"), script.replace("\n", "\r\n"));
        ProcessBuilder builder = new ProcessBuilder("cmd.exe", "/c", ".\\install-deps.bat " + String.join(" ", options));
        builder.environment().put("LOCALAPPDATA", _tmp.resolve("local").toString());
        builder.environment().put("ProgramFiles", _tmp.resolve("programs").toString());
        builder.environment().put("ProgramData", _tmp.resolve("data").toString());
        builder.environment().put("USERPROFILE", _tmp.resolve("home").toString());
        String system = System.getenv("SystemRoot") + "\\System32";
        return run(answer, builder, _bin + ";" + system + ";" + system + "\\WindowsPowerShell\\v1.0");
    }

    private void winget(int exitCode) throws IOException {
        batch("winget", exitCode);
    }

    private void batch(String name, int exitCode) throws IOException {
        Files.writeString(_bin.resolve(name + ".bat"), "@echo " + name + " %*>> \"%STARTED%\"\r\n@exit /b " + exitCode + "\r\n");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    public void windows() throws Exception {
        String command = "winget install --id MediaArea.MediaInfo --exact --source winget";
        String out = runBat("");
        assertTrue(out.contains("ERROR: no known package manager found"), out);
        assertEquals(1, _exitCode);

        winget(0);
        out = runBat("", "--dry-run");
        assertTrue(out.contains("\n  " + command + "\r\n"), out);
        assertEquals(0, _exitCode, out);
        out = runBat("n\r\n");
        assertTrue(out.contains("Nothing was installed."), out);
        assertEquals(1, _exitCode);
        runBat("", "--dryrun");
        assertEquals(2, _exitCode);
        assertEquals("", started());

        out = runBat("y\r\n");
        assertEquals(command, started());
        assertTrue(out.contains("no MediaInfo that works was found"), out);
        assertEquals(1, _exitCode);

        Files.delete(_started);
        winget(5);
        out = runBat("", "--yes");
        assertEquals(command + " --accept-source-agreements --accept-package-agreements", started());
        assertTrue(out.contains("ERROR: the command failed"), out);
        assertEquals(1, _exitCode);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    public void windowsWithoutWinget() throws Exception {
        batch("scoop", 0);
        assertTrue(runBat("", "--dry-run").contains("\n  scoop install mediainfo\r\n"));
        batch("choco", 0);
        assertTrue(runBat("", "--dry-run").contains("\n  choco install mediainfo-cli\r\n"));
        assertTrue(runBat("", "--dry-run", "--yes").contains("\n  choco install mediainfo-cli -y\r\n"));
        winget(0);
        assertTrue(runBat("", "--dry-run").contains("\n  winget install "));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    public void windowsAuto() throws Exception {
        batch("choco", 0);
        String out = runBat("", "--auto");
        assertFalse(out.contains("Run it now?"), out);
        assertEquals("choco install mediainfo-cli -y", started());
        assertEquals("", runBat("", "--auto"), "a slave that restarts all the time");
        assertEquals("choco install mediainfo-cli -y", started(), "started once");
        assertTrue(_slave.resolve("logs/install-deps.failed").toFile()
                .setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(49)));
        assertFalse(runBat("", "--auto").isEmpty());

        Files.writeString(Files.createDirectory(_slave.resolve("config")).resolve("slave.conf"), "mediainfo.path=C:/x.exe\r\n");
        assertEquals("", runBat("", "--auto"));
        assertEquals(0, _exitCode);
    }
}
