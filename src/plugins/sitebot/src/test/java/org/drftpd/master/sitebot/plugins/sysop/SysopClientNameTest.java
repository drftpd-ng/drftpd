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
package org.drftpd.master.sitebot.plugins.sysop;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.event.EventSubscriber;
import org.drftpd.master.network.BaseFtpConnection;
import org.drftpd.master.network.ClientName;
import org.drftpd.master.sitebot.plugins.sysop.event.SysopEvent;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.ListResourceBundle;
import java.util.Map;
import java.util.Properties;
import java.util.ResourceBundle;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The sysop announce of the CLNT client name */
public class SysopClientNameTest {

    private final BlockingQueue<SysopEvent> _events = new LinkedBlockingQueue<>();
    private final Subscriber _subscriber = new Subscriber(_events);
    private HashMap<String, Integer> _oldConfig;
    private TestConnection _conn;

    public static class Subscriber {
        private final BlockingQueue<SysopEvent> _events;

        Subscriber(BlockingQueue<SysopEvent> events) {
            _events = events;
        }

        @EventSubscriber
        public void onSysopEvent(SysopEvent event) {
            _events.add(event);
        }
    }

    static class TestConnection extends BaseFtpConnection {
        void login(String user) {
            _user = user;
            _authenticated = true;
            ClientName.loggedIn(this);
        }
    }

    @BeforeEach
    void setUp() {
        _oldConfig = SysopManager.CONFIG;
        SysopManager.CONFIG = new HashMap<>();
        // no LOGIN messages, only the client ones
        SysopManager.CONFIG.put("USER", 1);
        _conn = new TestConnection();
        GlobalContext.getEventService().subscribe(_subscriber);
    }

    @AfterEach
    void tearDown() {
        GlobalContext.getEventService().unsubscribe(_subscriber);
        SysopManager.CONFIG = _oldConfig;
    }

    private CommandRequest request(String command, String argument) {
        return new CommandRequest(command, argument, new DirectoryHandle("/"), "alice", _conn, new Properties());
    }

    /** USER answered 232, a login by certificate: the only one that needs no user manager */
    private void login() {
        _conn.login("alice");
        new SysopPostHook().doLOGINPostHook(request("USER", "alice"), new CommandResponse(232, "logged in"));
    }

    private void clnt(String name) {
        ClientName.received(_conn, name);
        new SysopPostHook().doCLNTPostHook(request("CLNT", name), new CommandResponse(200, "Command okay"));
    }

    private SysopEvent next() throws InterruptedException {
        return _events.poll(2, TimeUnit.SECONDS);
    }

    @Test
    void offByDefault() throws Exception {
        assertEquals(1, SysopManager.setting(new Properties(), "CLIENT", 1));
        for (Integer value : new Integer[]{null, 1, 3}) {
            SysopManager.CONFIG.put("CLIENT", value);
            clnt("before");
            login();
            clnt("after");
            assertNull(next(), "CLIENT=" + value);
        }
    }

    @Test
    void sentBeforeLogin() throws Exception {
        SysopManager.CONFIG.put("CLIENT", 0);
        clnt("FileZilla");
        assertNull(next(), "not logged in yet");
        login();
        SysopEvent event = next();
        assertNotNull(event);
        assertEquals("alice", event.getUsername());
        assertEquals("FileZilla", event.getClient());
        clnt("changed");
        assertNull(next(), "once per login");
    }

    @Test
    void sentAfterLoginIsAnnouncedOnce() throws Exception {
        SysopManager.CONFIG.put("CLIENT", 2);
        login();
        assertNull(next());
        clnt("lftp");
        assertEquals("lftp", next().getClient());
        clnt("lftp");
        clnt("other");
        assertNull(next());
    }

    @Test
    void noNameNoMessage() throws Exception {
        SysopManager.CONFIG.put("CLIENT", 0);
        login();
        new SysopPostHook().doCLNTPostHook(request("NOOP", "x"), new CommandResponse(200, "Command okay"));
        assertNull(next());
    }

    /** A plugin whose sysop.conf is the given text */
    private static SysopManager manager(Properties conf) {
        return new SysopManager() {
            @Override
            Properties readConf() {
                return conf;
            }
        };
    }

    private static Properties conf(String... pairs) {
        Properties p = new Properties();
        for (int i = 0; i < pairs.length; i += 2) {
            p.setProperty(pairs[i], pairs[i + 1]);
        }
        return p;
    }

    @Test
    void invalidValuesAtStartHideTheMessageAndKeepTheOthers() {
        SysopManager manager = manager(conf("CLIENT", "on", "PASS", "", "USER", "7", "BAN", "3 ", "KICK", "2"));
        manager.startPlugin();
        try {
            assertEquals(1, SysopManager.CONFIG.get("CLIENT"));
            assertEquals(1, SysopManager.CONFIG.get("PASS"));
            assertEquals(1, SysopManager.CONFIG.get("USER"));
            assertEquals(3, SysopManager.CONFIG.get("BAN"));
            assertEquals(2, SysopManager.CONFIG.get("KICK"));
            assertEquals(0, SysopManager.CONFIG.get("UNBAN"), "not set");
            assertFalse(SysopManager.showClient());
        } finally {
            manager.stopPlugin("test");
        }
    }

    @Test
    void reloadTrimsAndKeepsMutedMessagesMuted() {
        Properties conf = conf("CLIENT", "0 ", "DELUSER", "1", "TAKE", "1");
        SysopManager manager = manager(conf);
        manager.startPlugin();
        try {
            assertTrue(SysopManager.showClient(), "trailing space");
            conf.setProperty("CLIENT", "yes");
            conf.setProperty("DELUSER", "off");
            manager.onReloadEvent(null);
            assertFalse(SysopManager.showClient());
            assertEquals(1, SysopManager.CONFIG.get("DELUSER"));
            // the keys after the bad one are still read
            assertEquals(1, SysopManager.CONFIG.get("TAKE"));
            assertEquals(22 + 1, SysopManager.CONFIG.size());
        } finally {
            manager.stopPlugin("test");
        }
    }

    @Test
    void shippedSettingIsOff() throws Exception {
        Properties shipped = new Properties();
        try (var in = SysopManager.class.getResourceAsStream("/master/config/plugins/sysop.conf.dist")) {
            shipped.load(in);
        }
        assertEquals("1", shipped.getProperty("CLIENT"));
    }

    @Test
    void theNameIsNotEvaluated() throws Exception {
        Map<String, Object> env = new HashMap<>();
        env.put("user", "alice");
        env.put("bold", "");
        env.put("client", ClientName.sanitize("${user} ${client} ${nothing:-x}"));
        Properties shipped = new Properties();
        try (var in = SysopManager.class.getResourceAsStream(
                "/master/config/themes/irc/sysop.announcer.theme.default")) {
            shipped.load(in);
        }
        String out = org.drftpd.master.util.ReplacerUtils.jprintf(shipped.getProperty("sysop.client"), env);
        assertEquals("alice: client {user} {client} {nothing:-x}", out);
        assertFalse(out.contains("$"), out);
    }

    @Test
    void themeWithoutTheKey() {
        Map<String, Object> env = new HashMap<>();
        env.put("user", "alice");
        env.put("bold", "");
        env.put("client", "lftp");
        ResourceBundle old = new ListResourceBundle() {
            @Override
            protected Object[][] getContents() {
                return new Object[][]{{"sysop.success", "x"}};
            }
        };
        String out = org.drftpd.master.sitebot.plugins.sysop.announce.SysopAnnouncer.formatClient(env, old);
        assertTrue(out.equals("alice: client lftp"), out);
    }
}
