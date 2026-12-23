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
package org.drftpd.master.vfs.perms;

import org.drftpd.master.GlobalContext;
import org.drftpd.master.config.ConfigInterface;
import org.drftpd.master.tests.DummyGlobalContext;
import org.drftpd.master.tests.DummyUser;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.drftpd.master.vfs.InodeHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.StringTokenizer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins how perms.conf VFS lines (makedir, upload, ..., and their regex 'ex' variants) are parsed and
 * evaluated today, going through VFSPermissions.handleLine() like ConfigManager does.
 */
public class VFSPermissionsCharacterizationTest {

    private VFSPermissions _perms;
    private User _siteop;
    private User _user;
    private User _user1;

    public static User makeUser(String name, String... groups) {
        Set<String> groupSet = Set.of(groups);
        return new DummyUser(name) {
            @Override
            public boolean isMemberOf(String group) {
                return groupSet.contains(group);
            }
        };
    }

    /**
     * The VFS handlers register their rules through GlobalContext.getConfig().getVFSPermissions(),
     * give them a config that only knows our VFSPermissions.
     */
    public static DummyGlobalContext installConfig(VFSPermissions perms) throws Exception {
        DummyGlobalContext gc = new DummyGlobalContext();
        ConfigInterface cfg = (ConfigInterface) Proxy.newProxyInstance(ConfigInterface.class.getClassLoader(),
                new Class<?>[]{ConfigInterface.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getVFSPermissions")) {
                        return perms;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        Field f = GlobalContext.class.getDeclaredField("_config");
        f.setAccessible(true);
        f.set(gc, cfg);
        return gc;
    }

    /**
     * Same tokenisation as ConfigManager.readConf(): whitespace tokens, lower cased directive.
     */
    public static void line(VFSPermissions perms, String line) {
        StringTokenizer st = new StringTokenizer(line);
        perms.handleLine(st.nextToken().toLowerCase(), st);
    }

    private void line(String line) {
        line(_perms, line);
    }

    private boolean check(String type, User user, InodeHandle inode) {
        return _perms.checkPathPermission(type, user, inode);
    }

    private static DirectoryHandle dir(String path) {
        return new DirectoryHandle(path);
    }

    private static FileHandle file(String path) {
        return new FileHandle(path);
    }

    @BeforeEach
    void setUp() throws Exception {
        _perms = new VFSPermissions();
        installConfig(_perms);
        _siteop = makeUser("op", "siteop");
        _user = makeUser("joe", "users");
        _user1 = makeUser("user1", "users");
    }

    @Test
    public void testNoLineUsesDefaults() {
        assertFalse(check("makedir", _user, dir("/a")));
        assertTrue(_perms.checkPathPermission("makedir", _user, dir("/a"), true));
        assertFalse(_perms.hasPathPermissions("makedir"));
    }

    @Test
    public void testInvalidTypeThrows() {
        assertThrows(IllegalArgumentException.class, () -> check("makedirex", _user, dir("/a")));
        assertThrows(IllegalArgumentException.class, () -> check("bogus", _user, dir("/a")));
    }

    @Test
    public void testUnknownDirectiveThrows() {
        assertThrows(UnsupportedOperationException.class, () -> line("pre * =siteop"));
    }

    @Test
    public void testDirectiveIsCaseInsensitive() {
        line("MakeDir * *");
        assertTrue(check("makedir", _user, dir("/a")));
    }

    @Test
    public void testGlobUsersAndGroups() {
        line("makedir /usercanmakedir/* -user1 -user2 =group1");
        DirectoryHandle d = dir("/usercanmakedir/x");
        assertTrue(check("makedir", _user1, d));
        assertTrue(check("makedir", makeUser("user2"), d));
        assertTrue(check("makedir", makeUser("bob", "group1"), d));
        assertFalse(check("makedir", _user, d));
        assertFalse(check("makedir", _siteop, d));
        // no matching line: default false
        assertFalse(check("makedir", _user1, dir("/elsewhere/x")));
    }

    @Test
    public void testAllowAllAndDenyAll() {
        line("upload /pub/* *");
        line("upload /ro/* !*");
        assertTrue(check("upload", _user, file("/pub/f")));
        assertFalse(check("upload", _user, file("/ro/f")));
        assertFalse(check("upload", _siteop, file("/ro/f")));
        // '*' only matches authenticated users, '%' the null user
        assertFalse(check("upload", null, file("/pub/f")));
        line("download /anon/* %");
        assertTrue(check("download", null, file("/anon/f")));
        assertFalse(check("download", _user, file("/anon/f")));
    }

    @Test
    public void testNegatedGroupThenEveryone() {
        // users of =users are denied, everybody else allowed: the first matching ACL token wins
        line("delete * !=users *");
        assertFalse(check("delete", _user, file("/a/f")));
        assertTrue(check("delete", _siteop, file("/a/f")));
    }

    @Test
    public void testAclWithoutMatchIsDenied() {
        line("rename * =siteop");
        assertTrue(check("rename", _siteop, file("/a/f")));
        assertFalse(check("rename", _user, file("/a/f")));
    }

    @Test
    public void testFirstMatchingLineWinsInFileOrder() {
        line("makedir /incoming/* =siteop");
        line("makedir * *");
        assertFalse(check("makedir", _user, dir("/incoming/x")));
        assertTrue(check("makedir", _siteop, dir("/incoming/x")));
        assertTrue(check("makedir", _user, dir("/other/x")));
    }

    @Test
    public void testFirstMatchingLineWinsEvenWhenLaterLineWouldAllow() {
        line("makedir * !*");
        line("makedir /incoming/* *");
        assertFalse(check("makedir", _user, dir("/incoming/x")));
    }

    @Test
    public void testRegexDirectivesAreCheckedBeforeGlobLines() {
        // regex directives have priority 1, glob ones 100: the file order between the two does not matter
        line("makedir * *");
        line("makedirex [^\\p{ASCII}] !*");
        assertFalse(check("makedir", _user, dir("/incoming/café")));
        assertTrue(check("makedir", _user, dir("/incoming/cafe")));
    }

    @Test
    public void testRegexIsCaseInsensitiveAndFound() {
        line("makedirex ^/SECTION1/.*(sectionkeyword1|sectionkeyword2).*$ !*");
        line("makedir * *");
        assertFalse(check("makedir", _siteop, dir("/section1/Some.SectionKeyword2.Release")));
        assertTrue(check("makedir", _siteop, dir("/section2/Some.SectionKeyword2.Release")));
        // find() not matches(): a fragment is enough
        line("uploadex german !*");
        line("upload * *");
        assertFalse(check("upload", _user, file("/x/Some.GERMAN.Release/f.rar")));
        assertTrue(check("upload", _user, file("/x/Some.Release/f.rar")));
    }

    @Test
    public void testRegexWithQuotesEqualsAndHash() {
        // the path pattern is the first token, whatever it contains
        line("uploadex \"x=y#z !*");
        line("upload * *");
        assertFalse(check("upload", _user, file("/a/\"x=y#z.rar")));
        assertTrue(check("upload", _user, file("/a/xy.rar")));
        line("makedirex reason=x !*");
        line("makedir * *");
        assertFalse(check("makedir", _user, dir("/a/reason=x")));
        assertTrue(check("makedir", _user, dir("/a/reason")));
    }

    @Test
    public void testUnknownAclTokenNeverMatches() {
        // a token that is not %, *, -user, =group (optionally prefixed with !) never matches anybody
        line("makedirex german =siteop reason=foo");
        assertTrue(check("makedir", _siteop, dir("/a/german")));
        assertFalse(check("makedir", _user, dir("/a/german")));
        // an unknown token before a group does not stop the group from matching
        line("deleteex german reason=a =siteop");
        assertTrue(check("delete", _siteop, file("/a/german")));
        assertFalse(check("delete", _user, file("/a/german")));
        line("privpath /hidden/* reason=a =grp");
        assertFalse(_perms.checkPathPermission("privpath", makeUser("g", "grp"), dir("/hidden/x"), false, true));
        assertTrue(_perms.checkPathPermission("privpath", _user, dir("/hidden/x"), false, true));
        line("uploadex german reason=foo");
        assertFalse(check("upload", _siteop, file("/a/german")));
        assertFalse(check("upload", _user, file("/a/german")));
    }

    @Test
    public void testLineWithoutAclDeniesEveryone() {
        line("upload /x/*");
        assertFalse(check("upload", _siteop, file("/x/f")));
        assertTrue(_perms.hasPathPermissions("upload"));
    }

    @Test
    public void testInvalidRegexIsIgnored() {
        // the handler error is logged by PermissionWrapper and the line is skipped
        assertDoesNotThrow(() -> line("uploadex ([ !*"));
        assertFalse(_perms.hasPathPermissions("upload"));
    }

    @Test
    public void testPrivpathInvertedSemantic() {
        line("privpath /hidden_path/* =siteop");
        // invertUserSemantic=true answers "is it hidden from this user"
        assertTrue(_perms.checkPathPermission("privpath", _user, dir("/hidden_path/x"), false, true));
        assertFalse(_perms.checkPathPermission("privpath", _siteop, dir("/hidden_path/x"), false, true));
        assertFalse(_perms.checkPathPermission("privpath", _user, dir("/public/x"), false, true));
        assertNotNull(_perms.getPrivPathRegex(_user));
        assertNull(_perms.getPrivPathRegex(_siteop));
    }

    @Test
    public void testDirectoriesMatchWithTrailingSlash() {
        line("makedir /home/user1/* -user1");
        assertTrue(check("makedir", _user1, dir("/home/user1")));
        assertFalse(check("makedir", _user, dir("/home/user1")));
    }

    @Test
    public void testOwnVariantsAreSeparateTypes() {
        line("deleteown * *");
        line("delete * =siteop");
        assertTrue(check("deleteown", _user, file("/a/f")));
        assertFalse(check("delete", _user, file("/a/f")));
        line("renameownex ^/archive/ !*");
        assertFalse(check("renameown", _user, file("/archive/f")));
        assertFalse(check("rename", _user, file("/archive/f")));
    }
}
