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
package org.drftpd.mediainfo.common;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The programs are real processes: this JVM started again with one of the modes of {@link Program}. */
public class BoundedCommandTest {

    private static final Duration LONG = Duration.ofSeconds(60);

    public static class Program {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "print" -> {
                    System.err.println("error text");
                    System.out.println("normal text " + args[1]);
                }
                case "fail" -> System.exit(3);
                case "hang" -> Thread.sleep(600_000);
                case "flood" -> {
                    byte[] line = "0123456789".repeat(100_000).getBytes();
                    for (int i = 0; i < 10; i++) {
                        System.out.write(line);
                    }
                    System.out.flush();
                }
                case "child" -> new ProcessBuilder(command("hang")).inheritIO().start().waitFor();
                default -> throw new IllegalArgumentException(args[0]);
            }
        }
    }

    private static String[] command(String... args) {
        String classes = new File(Program.class.getProtectionDomain().getCodeSource().getLocation().getPath()).getPath();
        String[] command = new String[args.length + 4];
        command[0] = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        command[1] = "-cp";
        command[2] = classes;
        command[3] = Program.class.getName();
        System.arraycopy(args, 0, command, 4, args.length);
        return command;
    }

    @Test
    public void returnsTheOutput() throws Exception {
        // no shell: nothing in an argument is interpreted
        String odd = "a;b&c|d $HOME %PATH% (x)";
        BoundedCommand.Result result = BoundedCommand.run(LONG, false, command("print", odd));
        assertEquals(0, result.exitCode());
        assertEquals("normal text " + odd, result.output().lines().filter(l -> l.startsWith("normal")).findFirst().orElse(""));
        assertTrue(!result.output().contains("error text"));
        assertTrue(BoundedCommand.run(LONG, true, command("print", "x")).output().contains("error text"));
    }

    @Test
    public void returnsTheExitCode() throws Exception {
        assertEquals(3, BoundedCommand.run(LONG, false, command("fail")).exitCode());
    }

    @Test
    public void longOutputIsReadToTheEndButNotKept() throws Exception {
        BoundedCommand.Result result = BoundedCommand.run(LONG, false, command("flood"));
        assertEquals(0, result.exitCode());
        assertEquals(BoundedCommand.MAX_OUTPUT, result.output().length());
    }

    @Test
    public void aProgramThatHangsIsStopped() {
        stopped("hang");
    }

    /** As with a script that starts the real program. */
    @Test
    public void theProgramsItStartedAreStoppedToo() {
        stopped("child");
    }

    private static void stopped(String mode) {
        long before = children();
        long start = System.nanoTime();
        assertThrows(BoundedCommand.TimeoutException.class,
                () -> BoundedCommand.run(Duration.ofSeconds(3), false, command(mode)));
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(20).toNanos());
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (children() > before && System.nanoTime() < end) {
            Thread.onSpinWait();
        }
        assertEquals(before, children(), "processes left behind");
    }

    private static long children() {
        return ProcessHandle.current().descendants().filter(ProcessHandle::isAlive).count();
    }

    @Test
    public void aMissingProgramIsReported() {
        IOException e = assertThrows(BoundedCommand.StartException.class,
                () -> BoundedCommand.run(LONG, false, "no-such-program-for-this-test"));
        assertTrue(e.getMessage().contains("no-such-program-for-this-test"), e.getMessage());
    }
}
