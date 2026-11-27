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
package org.drftpd.master.sitebot;

import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.commands.usermanagement.expireduser.metadata.ExpiredUserData;
import org.drftpd.master.sitebot.SiteBotTestSupport.TestUser;
import org.drftpd.master.sitebot.SiteBotTestSupport.TestUserManager;
import org.drftpd.master.sitebot.event.InviteEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The details (ftp user, blowfish key) the bot keeps for an IRC nick must only be used for the
 * nick!user@host they were created for.
 */
public class SiteBotUserDetailsTest {

    private static final String ALICE = "Alice!alice@alice.example.org";
    private static final String OTHER = "Alice!other@other.example.net";
    private static final String ALICE_KEY = SiteBotTestSupport.BOT_NAME + "|alicekey|cbc";

    private TestUserManager _um;
    private TestUser _alice;
    private TestUser _carol;
    private SiteBot _bot;

    @BeforeEach
    public void setUp() throws Exception {
        TestUserManager um = SiteBotTestSupport.installUserManager();
        _um = um;
        _alice = um.add("alice", "secret");
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, SiteBotTestSupport.BOT_NAME + "|" + ALICE);
        _alice.getKeyedMap().setObject(UserDetails.BLOWKEY, ALICE_KEY);
        _carol = um.add("carol", "carolpass");
        _bot = SiteBotTestSupport.newBot();
    }

    @Test
    public void sameIdentReusesDetails() {
        UserDetails first = _bot.getUserDetails("Alice", ALICE);
        assertEquals("alice", first.getFtpUser());
        assertNotNull(first.getBlowCipher());
        assertSame(first, _bot.getUserDetails("Alice", ALICE));
        // nicks are case insensitive
        assertSame(first, _bot.getUserDetails("alice", ALICE));
    }

    @Test
    public void otherIdentDoesNotInheritFtpUser() {
        assertEquals("alice", _bot.getUserDetails("Alice", ALICE).getFtpUser());
        // Alice left without the bot seeing it (she only talked to it in private) and
        // someone else now uses the nick
        UserDetails other = _bot.getUserDetails("Alice", OTHER);
        assertNull(other.getFtpUser());
        assertNull(other.getBlowCipher());
        // Alice coming back gets her own details again
        assertEquals("alice", _bot.getUserDetails("Alice", ALICE).getFtpUser());
    }

    @Test
    public void otherIdentCannotReplaceStoredKey() {
        assertNotNull(_bot.getUserDetails("Alice", ALICE).getBlowCipher());
        // What a DH1080 exchange or SETBLOWFISH from the new user of the nick does
        _bot.getUserDetails("Alice", OTHER).setBlowCipher("otherkey", BlowfishManager.CBC);
        assertEquals(ALICE_KEY, _alice.getKeyedMap().getObjectString(UserDetails.BLOWKEY));
    }

    @Test
    public void sameIdentCanReplaceKey() {
        _bot.getUserDetails("Alice", ALICE).setBlowCipher("newkey", BlowfishManager.CBC);
        assertEquals(SiteBotTestSupport.BOT_NAME + "|newkey|cbc",
                _alice.getKeyedMap().getObjectString(UserDetails.BLOWKEY));
    }

    @Test
    public void nickChangeFollowsTheUser() {
        UserDetails details = _bot.getUserDetails("Alice", ALICE);
        _bot.onNickChange("Alice", "alice", "alice.example.org", "Alice_away");
        UserDetails after = _bot.getUserDetails("Alice_away", "Alice_away!alice@alice.example.org");
        assertSame(details, after);
        assertEquals("alice", after.getFtpUser());
        assertEquals("Alice_away", after.getNick());
        // private replies go to the new nick
        assertEquals("Alice_away", after.getOutputWriter().getDestination());
        // the old nick is free again
        assertNull(_bot.getUserDetails("Alice", OTHER).getFtpUser());
    }

    @Test
    public void nickChangeOfSomeoneElseDropsStaleDetails() {
        _bot.getUserDetails("Alice", ALICE);
        // Someone else had taken "Alice" (the bot didn't see Alice leave) and changes nick
        _bot.onNickChange("Alice", "other", "other.example.net", "Bob");
        assertNull(_bot.getUserDetails("Bob", "Bob!other@other.example.net").getFtpUser());
    }

    @Test
    public void quitDropsDetailsWhateverTheCaseOfTheNick() {
        UserDetails details = _bot.getUserDetails("Alice", ALICE);
        _bot.onQuit("Alice", "alice", "alice.example.org", "bye");
        UserDetails again = _bot.getUserDetails("Alice", ALICE);
        assertNotSame(details, again);
        // reconnecting with the same ident still finds the ftp user
        assertEquals("alice", again.getFtpUser());
    }

    @Test
    public void unusedDetailsExpire() {
        long now = System.currentTimeMillis();
        UserDetails details = _bot.getUserDetails("Alice", ALICE, now);
        assertSame(details, _bot.getUserDetails("Alice", ALICE, now + SiteBot.USER_IDLE_TIMEOUT_MILLIS));
        long later = now + 2 * SiteBot.USER_IDLE_TIMEOUT_MILLIS + 1;
        UserDetails rebuilt = _bot.getUserDetails("Alice", ALICE, later);
        assertNotSame(details, rebuilt);
        assertEquals("alice", rebuilt.getFtpUser());
    }

    @Test
    public void inviteStoresTheIdentOfTheInvitedNick() {
        _bot.onInviteEvent(new InviteEvent("INVITE", "Carol", _carol, SiteBotTestSupport.BOT_NAME));
        _bot.onServerResponse(ReplyConstants.RPL_WHOISUSER,
                "drftpd Carol carol carol.example.org * :Carol");
        assertEquals(SiteBotTestSupport.BOT_NAME + "|Carol!carol@carol.example.org",
                _carol.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
        assertEquals("carol", _bot.getUserDetails("Carol", "Carol!carol@carol.example.org").getFtpUser());
    }

    @Test
    public void inviteFromIrcDoesNotUseWhoisReply() {
        _bot.onInviteEvent(new InviteEvent("INVITE", "Carol", "Carol!carol@carol.example.org", _carol,
                SiteBotTestSupport.BOT_NAME));
        // someone else holds the nick when the reply to any WHOIS arrives
        _bot.onServerResponse(ReplyConstants.RPL_WHOISUSER, "drftpd Carol other other.example.net * :Other");
        assertEquals("", _carol.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void pendingInviteDroppedWhenNickQuits() {
        _bot.onInviteEvent(new InviteEvent("INVITE", "Carol", _carol, SiteBotTestSupport.BOT_NAME));
        _bot.onQuit("Carol", "carol", "carol.example.org", "bye");
        _bot.onServerResponse(ReplyConstants.RPL_WHOISUSER, "drftpd Carol other other.example.net * :Other");
        assertEquals("", _carol.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void pendingInviteDroppedWhenNickChanges() {
        _bot.onInviteEvent(new InviteEvent("INVITE", "Carol", _carol, SiteBotTestSupport.BOT_NAME));
        _bot.onNickChange("Carol", "carol", "carol.example.org", "Carol2");
        _bot.onServerResponse(ReplyConstants.RPL_WHOISUSER, "drftpd Carol other other.example.net * :Other");
        assertEquals("", _carol.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }

    @Test
    public void inviteWithoutUserIsIgnored() {
        assertDoesNotThrow(() -> _bot.onInviteEvent(new InviteEvent("INVITE", "Carol", null,
                SiteBotTestSupport.BOT_NAME)));
    }

    @Test
    public void detailsAreBuiltWithoutHoldingTheLock() throws Exception {
        java.lang.reflect.Field f = SiteBot.class.getDeclaredField("_users");
        f.setAccessible(true);
        Object users = f.get(_bot);
        boolean[] held = {false};
        _um.onGetAllUsers = () -> held[0] |= Thread.holdsLock(users);
        assertEquals("alice", _bot.getUserDetails("Alice", ALICE).getFtpUser());
        assertFalse(held[0], "the user database was read while holding the lock of the known users");
    }

    @Test
    public void replacedLinkStopsAtOnce() {
        UserDetails details = _bot.getUserDetails("Alice", ALICE);
        assertEquals("alice", details.getFtpUser());
        // e.g. SITE CHANGE or an !ident from another host
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, SiteBotTestSupport.BOT_NAME + "|Alice!alice@elsewhere.example.org");
        assertNull(details.getFtpUser());
    }

    @Test
    public void linkOfAnotherBotDoesNotCount() {
        UserDetails details = _bot.getUserDetails("Alice", ALICE);
        assertEquals("alice", details.getFtpUser());
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "otherbot|" + ALICE);
        assertNull(details.getFtpUser());
    }

    @Test
    public void linkMovedToAnotherUserIsFollowed() {
        UserDetails details = _bot.getUserDetails("Alice", ALICE);
        assertEquals("alice", details.getFtpUser());
        // the same IRC user did !ident carol
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        _carol.getKeyedMap().setObject(UserManagement.IRCIDENT, SiteBotTestSupport.BOT_NAME + "|" + ALICE);
        assertEquals("carol", details.getFtpUser());
    }

    @Test
    public void expiredAccountRunsCommandsAsUnknown() {
        UserDetails details = _bot.getUserDetails("Alice", ALICE);
        assertEquals("alice", details.getFtpUser());
        _alice.getKeyedMap().setObject(ExpiredUserData.EXPIRES, new java.util.Date(System.currentTimeMillis() - 60000L));
        assertNull(details.getFtpUser());
        assertNull(_bot.getUserDetails("Alice", ALICE).getFtpUser());
        // reactivated: the link works again
        _alice.getKeyedMap().setObject(ExpiredUserData.EXPIRES, new java.util.Date(System.currentTimeMillis() + 3600000L));
        assertEquals("alice", details.getFtpUser());
    }

    @Test
    public void deletedAccountRunsCommandsAsUnknown() {
        UserDetails details = _bot.getUserDetails("Alice", ALICE);
        assertEquals("alice", details.getFtpUser());
        _alice.setDeleted(true);
        assertNull(details.getFtpUser());
        assertNull(_bot.getUserDetails("Alice", ALICE).getFtpUser());
    }

    @Test
    public void forgetFtpUserDropsItsDetails() {
        UserDetails details = _bot.getUserDetails("Alice", ALICE);
        assertEquals("alice", details.getFtpUser());
        // what !unident does after unsetting the ident
        _alice.getKeyedMap().setObject(UserManagement.IRCIDENT, "");
        _bot.forgetFtpUser("alice");
        assertNull(_bot.getUserDetails("Alice", ALICE).getFtpUser());
    }

    @Test
    public void failedInviteDoesNotStoreTheIdent() {
        // !invite alice <wrong password> from Mallory
        _bot.onInviteEvent(new InviteEvent("BINVITE", "Mallory", _alice, SiteBotTestSupport.BOT_NAME));
        _bot.onServerResponse(ReplyConstants.RPL_WHOISUSER,
                "drftpd Mallory mallory mallory.example.net * :Mallory");
        assertEquals(SiteBotTestSupport.BOT_NAME + "|" + ALICE,
                _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
        assertNull(_bot.getUserDetails("Mallory", "Mallory!mallory@mallory.example.net").getFtpUser());
    }

    @Test
    public void whoisReplyDoesNotLinkStaleDetails() {
        _bot.getUserDetails("Alice", ALICE);
        // A WHOIS reply for the nick that wasn't asked for by an invite
        _bot.onServerResponse(ReplyConstants.RPL_WHOISUSER,
                "drftpd Alice other other.example.net * :Other");
        assertEquals(SiteBotTestSupport.BOT_NAME + "|" + ALICE,
                _alice.getKeyedMap().getObjectString(UserManagement.IRCIDENT));
    }
}
