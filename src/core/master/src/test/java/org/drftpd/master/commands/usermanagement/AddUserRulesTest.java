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
package org.drftpd.master.commands.usermanagement;

import org.drftpd.common.extensibility.PluginInterface;
import org.drftpd.master.GlobalContext;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.usermanagement.ipsecurity.IpSecurityManager;
import org.drftpd.master.commands.usermanagement.ipsecurity.hooks.IpSecurityHooks;
import org.drftpd.master.commands.usermanagement.securepass.SecurePassManager;
import org.drftpd.master.commands.usermanagement.securepass.hooks.SecurePassHooks;
import org.drftpd.master.network.Session;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The rules of securepass.conf and ipsecurity.conf see the same words as SITE ADDUSER and SITE GADDUSER, also with
 * tabs or several spaces between them.
 */
class AddUserRulesTest {

    private static final String GOOD = "goodpassword";

    private GlobalContext _previous;
    private final List<String> _checkedMasks = new ArrayList<>();

    private class TestContext extends GlobalContext {
        TestContext() {
            _previous = _gctx;
            _gctx = this;
        }

        @Override
        public List<PluginInterface> getPlugins() {
            return List.of(new SecurePassManager() {
                @Override
                public boolean checkPASS(String password, User user) {
                    return password.equals(GOOD);
                }

                @Override
                public String outputConfs(User user) {
                    return "refused";
                }
            }, new IpSecurityManager() {
                @Override
                public boolean checkIP(String ident, String octets, int numip, User user) {
                    _checkedMasks.add(ident + "@" + octets);
                    return !octets.equals("*");
                }

                @Override
                public String outputConfs(User user) {
                    return "refused";
                }
            });
        }

        void restore() {
            _gctx = _previous;
        }
    }

    private TestContext _context;

    @BeforeEach
    void setUp() {
        _context = new TestContext();
    }

    @AfterEach
    void tearDown() {
        _context.restore();
    }

    private static CommandRequest request(String argument) {
        CommandRequest request = new CommandRequest("SITE ADDUSER", argument, new DirectoryHandle("/"), "op", new Session() {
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
        }, new Properties());
        request.setAllowed(true); // as the command manager does before the hooks
        return request;
    }

    private static boolean passwordAllowed(String argument, boolean group) {
        CommandRequest request = request(argument);
        SecurePassHooks hooks = new SecurePassHooks();
        return (group ? hooks.doSecurePassGADDUSERPreCheck(request) : hooks.doSecurePassADDUSERPreCheck(request)).isAllowed();
    }

    private static boolean masksAllowed(String argument, boolean group) {
        CommandRequest request = request(argument);
        IpSecurityHooks hooks = new IpSecurityHooks();
        return (group ? hooks.doIpSecurityGADDUSERPreCheck(request) : hooks.doIpSecurityADDUSERPreCheck(request)).isAllowed();
    }

    @Test
    void thePasswordIsCheckedWhateverIsBeforeIt() {
        for (String space : new String[]{" ", "\t", "  ", " \t "}) {
            assertFalse(passwordAllowed("bob" + space + "abc", false));
            assertFalse(passwordAllowed("bob" + space + "abc x@1.2.3.4", false));
            assertTrue(passwordAllowed("bob" + space + GOOD, false));
            assertFalse(passwordAllowed("grp" + space + "bob" + space + "abc", true));
            assertTrue(passwordAllowed("grp" + space + "bob" + space + GOOD, true));
        }
        // a good word behind the real password does not help
        assertFalse(passwordAllowed("bob\tabc " + GOOD, false));
    }

    @Test
    void theMasksAreCheckedToo() {
        for (String space : new String[]{" ", "\t", "  "}) {
            assertFalse(masksAllowed("bob" + space + GOOD + space + "*@*", false));
            assertTrue(masksAllowed("bob" + space + GOOD + space + "x@1.2.3.4", false));
            assertFalse(masksAllowed("grp" + space + "bob" + space + GOOD + space + "*@*", true));
        }
        assertTrue(_checkedMasks.contains("x@1.2.3.4"), _checkedMasks.toString());
    }

    @Test
    void aMissingPasswordIsLeftToTheCommand() {
        assertTrue(passwordAllowed("bob", false));
        assertTrue(passwordAllowed("bob\t", false));
    }
}
