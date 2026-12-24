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

import org.drftpd.common.io.PermissionDeniedException;
import org.drftpd.master.commands.CommandResponse;
import org.drftpd.master.commands.StandardCommandManager;
import org.drftpd.master.permissions.Permission;
import org.drftpd.master.usermanager.User;
import org.drftpd.master.vfs.DirectoryHandle;
import org.drftpd.master.vfs.FileHandle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.StringTokenizer;

import static org.drftpd.master.vfs.perms.VFSPermissionsCharacterizationTest.installConfig;
import static org.drftpd.master.vfs.perms.VFSPermissionsCharacterizationTest.makeUser;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Optional reason=... on VFS perms.conf lines (issue #59).
 */
public class VFSPermissionsDenyReasonTest {

    private VFSPermissions _perms;
    private User _siteop;
    private User _user;

    @BeforeEach
    void setUp() throws Exception {
        _perms = new VFSPermissions();
        installConfig(_perms);
        _siteop = makeUser("op", "siteop");
        _user = makeUser("joe", "users");
    }

    private void line(String line) {
        VFSPermissionsCharacterizationTest.line(_perms, line);
    }

    private static PermsLineAcl acl(String rest) {
        return PermsLineAcl.parse(new StringTokenizer(rest));
    }

    private PermissionDecision makedir(User user, String path) {
        return _perms.checkPathPermissionDecision("makedir", user, new DirectoryHandle(path));
    }

    @Test
    public void testIsOpenToOthers() {
        for (String open : List.of("*", "=siteop *", "!=leech *", "!-joe !=leech *", "!% *", "* !*")) {
            assertTrue(new Permission(open).isOpenToOthers(), open);
        }
        for (String closed : List.of("", "=siteop", "-joe =siteop !*", "!*", "!* *", "!=leech", "%")) {
            assertFalse(new Permission(closed).isOpenToOthers(), closed);
        }
    }

    @Test
    public void testParseWithoutReason() {
        PermsLineAcl acl = acl("=siteop -user1 !*");
        assertEquals(List.of("=siteop", "-user1", "!*"), acl.users());
        assertNull(acl.reason());
        assertNull(acl("").reason());
        assertTrue(acl("").users().isEmpty());
    }

    @Test
    public void testParseQuotedReason() {
        PermsLineAcl acl = acl("=siteop !* reason=\"German releases are not allowed here\"");
        assertEquals(List.of("=siteop", "!*"), acl.users());
        assertEquals("German releases are not allowed here", acl.reason());
    }

    @Test
    public void testParseQuotedReasonCollapsesSpacesAndIgnoresCase() {
        PermsLineAcl acl = acl("!*   REASON=\"No   nukes\there\"");
        assertEquals(List.of("!*"), acl.users());
        assertEquals("No nukes here", acl.reason());
    }

    @Test
    public void testParseSingleWordReason() {
        PermsLineAcl acl = acl("=siteop !* reason=Forbidden");
        assertEquals(List.of("=siteop", "!*"), acl.users());
        assertEquals("Forbidden", acl.reason());
    }

    @Test
    public void testParseQuotedReasonKeepsInnerQuotesAndHash() {
        assertEquals("use \"x\" or #z", acl("!* reason=\"use \"x\" or #z\"").reason());
        // only one pair of surrounding quotes is removed
        assertEquals("\"a\"", acl("!* reason=\"\"a\"\"").reason());
        // a single word keeps an unbalanced quote
        assertEquals("\"a", acl("!* reason=\"a").reason());
    }

    @Test
    public void testUnrecognisedReasonKeepsTheOldAcl() {
        // not last and not quoted to the end of the line: the old meaning, every token stays in the ACL
        PermsLineAcl acl = acl("reason=a =siteop");
        assertEquals(List.of("reason=a", "=siteop"), acl.users());
        assertNull(acl.reason());
        acl = acl("!* reason=No nukes here");
        assertEquals(List.of("!*", "reason=No", "nukes", "here"), acl.users());
        assertNull(acl.reason());
        acl = acl("!* reason=\"open quote only");
        assertNull(acl.reason());
        assertEquals(4, acl.users().size());
        // a word that looks like an ACL entry inside quotes: old meaning too
        acl = acl("=siteop reason=\"use * or -y\"");
        assertEquals(List.of("=siteop", "reason=\"use", "*", "or", "-y\""), acl.users());
        assertNull(acl.reason());
    }

    @Test
    public void testParseEmptyReasonIsNoReason() {
        assertNull(acl("!* reason=").reason());
        assertNull(acl("!* reason=\"\"").reason());
        assertNull(acl("!* reason=\" \"").reason());
        assertEquals(List.of("!*"), acl("!* reason=").users());
    }

    @Test
    public void testControlCharactersAreRemoved() {
        assertEquals("a b", PermsLineAcl.cleanReason("a\u0007b"));
        assertNull(PermsLineAcl.cleanReason("\u0000"));
    }

    @Test
    public void testIssueExample() {
        line("makedirex [._-](chinese|german|italian)[._-] !* reason=\"German releases are not allowed here\"");
        line("makedir * *");
        PermissionDecision d = makedir(_user, "/0DAY/10-29-2016/BLABLA.German-DELiGHT");
        assertFalse(d.allowed());
        assertEquals("German releases are not allowed here", d.denyReason());
        assertFalse(_perms.checkPathPermission("makedir", _user, new DirectoryHandle("/0DAY/BLABLA.German-DELiGHT")));
        PermissionDecision ok = makedir(_user, "/0DAY/10-29-2016/BLABLA-DELiGHT");
        assertTrue(ok.allowed());
        assertNull(ok.denyReason());
    }

    @Test
    public void testRegexWithQuotesEqualsAndHashAndReason() {
        line("uploadex \"x=y#z !* reason=\"no \"x\" here\"");
        line("upload * *");
        PermissionDecision d = _perms.checkPathPermissionDecision("upload", _user, new FileHandle("/a/\"x=y#z.rar"));
        assertFalse(d.allowed());
        assertEquals("no \"x\" here", d.denyReason());
        assertTrue(_perms.checkPathPermission("upload", _user, new FileHandle("/a/xy")));
        line("makedirex reason=x !* reason=\"nope\"");
        assertEquals("nope", makedir(_user, "/a/reason=x").denyReason());
        assertFalse(makedir(_user, "/a/reason").allowed());
        assertNull(makedir(_user, "/a/reason").denyReason());
    }

    @Test
    public void testUnrecognisedReasonBehavesAsBefore() {
        // same result as before the feature (see VFSPermissionsCharacterizationTest), and no text sent
        line("makedirex german reason=a =siteop");
        assertTrue(makedir(_siteop, "/a/german").allowed());
        assertFalse(makedir(_user, "/a/german").allowed());
        assertNull(makedir(_user, "/a/german").denyReason());
        line("privpath /hidden/* reason=a =grp");
        assertFalse(_perms.checkPathPermission("privpath", makeUser("g", "grp"), new DirectoryHandle("/hidden/x"), false, true));
        assertTrue(_perms.checkPathPermission("privpath", _user, new DirectoryHandle("/hidden/x"), false, true));
    }

    @Test
    public void testReasonDoesNotChangeTheAcl() {
        line("makedirex german =siteop reason=\"Only siteops\"");
        assertTrue(makedir(_siteop, "/a/german").allowed());
        assertNull(makedir(_siteop, "/a/german").denyReason());
        assertFalse(makedir(_user, "/a/german").allowed());
        assertEquals("Only siteops", makedir(_user, "/a/german").denyReason());
        // same answers as the boolean API
        assertTrue(_perms.checkPathPermission("makedir", _siteop, new DirectoryHandle("/a/german")));
        assertFalse(_perms.checkPathPermission("makedir", _user, new DirectoryHandle("/a/german")));
    }

    @Test
    public void testFirstMatchWinsAndOnlyItsReason() {
        line("makedir /incoming/* !*");
        line("makedir * !* reason=\"later rule\"");
        PermissionDecision d = makedir(_user, "/incoming/x");
        assertFalse(d.allowed());
        // the deciding rule has no reason: today's reply
        assertNull(d.denyReason());
        assertEquals("later rule", makedir(_user, "/other/x").denyReason());
    }

    @Test
    public void testRegexBeforeGlobKeepsItsReason() {
        line("makedir * !* reason=\"glob\"");
        line("makedirex german !* reason=\"regex\"");
        assertEquals("regex", makedir(_user, "/a/german").denyReason());
        assertEquals("glob", makedir(_user, "/a/other").denyReason());
    }

    @Test
    public void testAllowingRuleWithReasonGivesNoReason() {
        line("makedir * * reason=\"never shown\"");
        PermissionDecision d = makedir(_user, "/a");
        assertTrue(d.allowed());
        assertNull(d.denyReason());
    }

    @Test
    public void testNoMatchUsesDefaultsWithoutRule() {
        line("makedir /x/* * reason=\"x\"");
        PermissionDecision d = makedir(_user, "/y/z");
        assertFalse(d.allowed());
        assertNull(d.matchedRule());
        assertNull(d.denyReason());
        PermissionDecision w = _perms.checkPathPermissionDecision("wipe", _user, new DirectoryHandle("/y"), true);
        assertTrue(w.allowed());
        assertNull(w.denyReason());
    }

    @Test
    public void testDecisionInvalidTypeThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> _perms.checkPathPermissionDecision("makedirex", _user, new DirectoryHandle("/a")));
    }

    @Test
    public void testReplyWithoutReasonIsUnchanged() {
        CommandResponse generic = StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED");
        for (CommandResponse r : List.of(
                StandardCommandManager.deniedResponse("RESPONSE_530_ACCESS_DENIED", new PermissionDeniedException("You are not allowed to create a directory at /secret")),
                StandardCommandManager.deniedResponse("RESPONSE_530_ACCESS_DENIED", new PathPermissionDeniedException("internal /secret", (String) null)),
                StandardCommandManager.deniedResponse("RESPONSE_530_ACCESS_DENIED", (String) null))) {
            assertEquals(530, r.getCode());
            assertEquals(generic.getMessage(), r.getMessage());
            assertEquals("Access denied", r.getMessage());
        }
        CommandResponse r550 = StandardCommandManager.deniedResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN",
                new PermissionDeniedException("Wiping this path is not allowed"));
        assertEquals(550, r550.getCode());
        assertEquals(StandardCommandManager.genericResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN").getMessage(), r550.getMessage());
    }

    @Test
    public void testReplyWithReason() {
        line("makedirex german !* reason=\"German releases are not allowed here\"");
        PathPermissionDeniedException e = new PathPermissionDeniedException(
                "You are not allowed to create a directory at /0DAY/x", makedir(_user, "/0DAY/x.German-GRP"));
        CommandResponse r = StandardCommandManager.deniedResponse("RESPONSE_530_ACCESS_DENIED", e);
        assertEquals(530, r.getCode());
        assertEquals("Access denied: German releases are not allowed here", r.getMessage());
        // nothing internal: no path, no pattern
        assertFalse(r.getMessage().contains("/0DAY"));
        assertFalse(r.getMessage().contains("german"));
        CommandResponse r550 = StandardCommandManager.deniedResponse("RESPONSE_550_REQUESTED_ACTION_NOT_TAKEN", e);
        assertEquals(550, r550.getCode());
        assertEquals("Access denied: German releases are not allowed here", r550.getMessage());
        // the shared generic response is not modified
        assertEquals("Access denied", StandardCommandManager.genericResponse("RESPONSE_530_ACCESS_DENIED").getMessage());
    }
}
