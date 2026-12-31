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
package org.drftpd.mediainfo.slave;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;
import org.drftpd.common.network.AsyncCommandArgument;
import org.drftpd.common.network.AsyncResponse;
import org.drftpd.common.util.BindAddressList;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfo;
import org.drftpd.mediainfo.common.AsyncResponseMediaInfoStatus;
import org.drftpd.slave.Slave;
import org.drftpd.slave.protocol.SlaveProtocolCentral;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A slave without MediaInfo used to be refused by the master: the handler threw, so the slave did not have the
 * protocol the master asks for. Runs in a JVM of its own, because the PATH of a running JVM can't be changed.
 */
public class SlaveWithoutMediaInfoTest {

    /** The connection to the master: hands out the list of the master and swallows the reply. */
    static class FakeSlave extends Slave {
        private FakeSlave() throws Exception {
            super(null); // never called, the constructor of Slave connects to the master
        }

        @Override
        public Properties getConfig() {
            Properties cfg = new Properties();
            // the search would find a MediaInfo installed on the machine that runs the tests
            cfg.setProperty("mediainfo.path", "no/such/mediainfo");
            String required = System.getProperty("test.required");
            if (required != null) {
                cfg.setProperty("mediainfo.required", required);
            }
            return cfg;
        }

        @Override
        public BindAddressList getDataBindIPs() {
            return BindAddressList.of("bind.ip");
        }

        @Override
        public Object readFromMaster() {
            return List.of("BasicProtocol", "MediaInfoProtocol");
        }

        @Override
        public ObjectOutputStream getOutputStream() {
            try {
                return new ObjectOutputStream(new ByteArrayOutputStream());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public static class Main {
        public static void main(String[] args) throws Exception {
            Configurator.setRootLevel(Level.INFO);
            Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            Slave slave = (Slave) unsafe.getClass().getMethod("allocateInstance", Class.class)
                    .invoke(unsafe, FakeSlave.class);
            SlaveProtocolCentral central = new SlaveProtocolCentral(slave);
            central.handshakeWithMaster();
            System.out.println("HANDSHAKE OK");
            for (int i = 0; i < 3; i++) {
                AsyncResponse reply = central.handleCommand(new AsyncCommandArgument("0" + i, "mediaInfo", "/a.mkv"));
                System.out.println("REPLY " + ((AsyncResponseMediaInfo) reply).getMediaInfo());
            }
            AsyncResponse status = central.handleCommand(new AsyncCommandArgument("09", "mediaInfoStatus", ""));
            System.out.println("PROBLEM " + ((AsyncResponseMediaInfoStatus) status).getProblem());
        }
    }

    private record Run(int exitValue, String text) {
    }

    private static Run run(Path dir, String... options) throws Exception {
        // the class path is too long for a Windows command line
        Path args = Files.writeString(dir.resolve("java.args"), String.join("\n", options) + "\n-cp \""
                + System.getProperty("java.class.path").replace("\\", "\\\\") + "\"\n" + Main.class.getName() + "\n");
        Path out = dir.resolve("out.txt");
        ProcessBuilder builder = new ProcessBuilder(
                System.getProperty("java.home") + File.separator + "bin" + File.separator + "java", "@" + args)
                .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(out.toFile());
        builder.environment().keySet().removeIf(name -> name.equalsIgnoreCase("PATH"));
        builder.environment().put("PATH", dir.toString());
        Process process = builder.start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the slave hangs");
        return new Run(process.exitValue(), Files.readString(out));
    }

    @Test
    public void connectsAndAnswersWithoutMediaInfo(@TempDir Path dir) throws Exception {
        Run run = run(dir);
        String text = run.text();

        assertEquals(0, run.exitValue(), text);
        assertTrue(text.contains("HANDSHAKE OK"), text);
        assertEquals(3, text.lines().filter(l -> l.equals("REPLY null")).count(), text);
        assertTrue(text.contains("PROBLEM mediainfo.path=no/such/mediainfo does not exist"), text);
        List<String> warnings = text.lines().filter(l -> l.contains("MediaInfo does not work on this slave")).toList();
        assertEquals(1, warnings.size(), "one warning, not one per file: " + text);
        assertTrue(warnings.getFirst().contains("https://mediaarea.net/en/MediaInfo"), warnings.getFirst());
        assertFalse(text.contains("FATAL"), text);
        assertFalse(text.contains("\tat "), "no stack trace: " + text);
    }

    @Test
    public void isRefusedWhenMediaInfoIsRequired(@TempDir Path dir) throws Exception {
        Run run = run(dir, "-Dtest.required=true");

        assertNotEquals(0, run.exitValue(), run.text());
        assertFalse(run.text().contains("HANDSHAKE OK"), run.text());
        assertTrue(run.text().contains("MediaInfoProtocol not found"), run.text());
        assertTrue(run.text().contains("mediainfo.required=true in slave.conf, but MediaInfo does not work: "
                + "mediainfo.path=no/such/mediainfo does not exist"), run.text());
    }
}
