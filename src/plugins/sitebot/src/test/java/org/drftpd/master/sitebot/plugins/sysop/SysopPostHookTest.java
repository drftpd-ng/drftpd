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
import org.drftpd.master.sitebot.plugins.sysop.event.SysopEvent;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Properties;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

public class SysopPostHookTest {

    public static final class Subscriber {
        private final BlockingQueue<SysopEvent> _events;

        private Subscriber(BlockingQueue<SysopEvent> events) {
            _events = events;
        }

        @EventSubscriber
        public void onSysopEvent(SysopEvent event) {
            _events.add(event);
        }
    }

    @Test
    public void testDefaultNamesUnchanged() {
        assertEquals("CHPASS bob", SysopPostHook.formatMessage("CHPASS", "doSITE_CHPASS", "site chpass", "bob secret"));
        assertEquals("ADDUSER bob", SysopPostHook.formatMessage("ADDUSER", "doSITE_ADDUSER", "site adduser", "bob secret *@1.2.3.4"));
        assertEquals("GADDUSER grp bob", SysopPostHook.formatMessage("GADDUSER", "doSITE_GADDUSER", "site gadduser", "grp bob secret"));
        assertEquals("PASSWD ********", SysopPostHook.formatMessage("PASSWD", "doSITE_PASSWD", "site passwd", "secret"));
        assertEquals("TAGLINE hello world", SysopPostHook.formatMessage("TAGLINE", "doSITE_TAGLINE", "site tagline", "hello world"));
        assertEquals("DELUSER bob", SysopPostHook.formatMessage("DELUSER", "doSITE_DELUSER", "site deluser", "bob"));
        // no method known: the default names still apply
        assertEquals("CHPASS bob", SysopPostHook.formatMessage("CHPASS", null, "site chpass", "bob secret"));
        // bad syntax is not announced
        assertNull(SysopPostHook.formatMessage("CHPASS", "doSITE_CHPASS", "site chpass", "bob"));
        assertNull(SysopPostHook.formatMessage("CHPASS", "doSITE_CHPASS", "site chpass", null));
        assertNull(SysopPostHook.formatMessage("GADDUSER", "doSITE_GADDUSER", "site gadduser", "grp"));
    }

    @Test
    public void testRenamedCommandsMasked() {
        assertEquals("SETPW bob", SysopPostHook.formatMessage("SETPW", "doSITE_CHPASS", "site setpw", "bob secret"));
        assertEquals("NU bob", SysopPostHook.formatMessage("NU", "doSITE_ADDUSER", "site nu", "bob secret *@1.2.3.4"));
        assertEquals("GNU grp bob", SysopPostHook.formatMessage("GNU", "doSITE_GADDUSER", "site gnu", "grp bob secret"));
        assertEquals("MYPW ********", SysopPostHook.formatMessage("MYPW", "doSITE_PASSWD", "site mypw", "secret"));
    }

    @Test
    public void testRenamedChpassNotAnnounced() throws Exception {
        if (SysopManager.CONFIG == null) {
            SysopManager.CONFIG = new HashMap<>();
        }
        BlockingQueue<SysopEvent> events = new LinkedBlockingQueue<>();
        Subscriber subscriber = new Subscriber(events);
        GlobalContext.getEventService().subscribe(subscriber);
        try {
            Properties p = new Properties();
            p.setProperty("method", "doSITE_CHPASS");
            // (argument, command, directory, user)
            CommandRequest request = new CommandRequest("bob hunter2secret", "site setpw",
                    new DirectoryHandle("/"), "siteop");
            request.setProperties(p);
            new SysopPostHook().doSITEPostHook(request, new CommandResponse(200, "Password changed"));
            SysopEvent event = events.poll(10, TimeUnit.SECONDS);
            assertNotNull(event);
            assertFalse(event.getMessage().contains("hunter2secret"), event.getMessage());
            assertEquals("SETPW bob", event.getMessage());
        } finally {
            GlobalContext.getEventService().unsubscribe(subscriber);
        }
    }
}
