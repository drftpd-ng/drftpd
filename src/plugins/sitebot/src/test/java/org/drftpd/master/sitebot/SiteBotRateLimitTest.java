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

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.drftpd.master.commands.CommandRequest;
import org.drftpd.master.commands.usermanagement.UserManagement;
import org.drftpd.master.sitebot.SiteBotTestSupport.TestUser;
import org.drftpd.master.sitebot.SiteBotTestSupport.TestUserManager;
import org.drftpd.master.sitebot.commands.UserHandler;
import org.drftpd.master.sitebot.config.SiteBotConfig;
import org.drftpd.master.vfs.DirectoryHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the bot sends in answer to lines of other IRC users: everything at normal rates, a limited
 * number of lines when there are many. Lines go in through handleLine(), like from the server.
 */
public class SiteBotRateLimitTest {

    private static final String ALICE = "Alice!alice@alice.example.org";

    private final AtomicLong _now = new AtomicLong(1_000_000L);
    private final StringWriter _sent = new StringWriter();
    private final List<String> _warnings = new ArrayList<>();
    private TestUserManager _um;
    private SiteBot _bot;
    private AbstractAppender _appender;
    private int _commandsRun = 0;

    @BeforeEach
    public void setUp() {
        _um = SiteBotTestSupport.installUserManager();
        _appender = new AbstractAppender("ratelimit-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                if (event.getLevel().isMoreSpecificThan(Level.WARN)) {
                    _warnings.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        _appender.start();
        ((Logger) LogManager.getLogger(SiteBot.class)).addAppender(_appender);
    }

    @AfterEach
    public void tearDown() {
        ((Logger) LogManager.getLogger(SiteBot.class)).removeAppender(_appender);
        _appender.stop();
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Properties properties(String... keysAndValues) {
        Properties p = SiteBotSaslConnectTest.baseProperties(6667, false);
        p.setProperty("command.trigger", "!");
        for (int i = 0; i < keysAndValues.length; i += 2) {
            p.setProperty(keysAndValues[i], keysAndValues[i + 1]);
        }
        return p;
    }

    /** A bot that believes to be connected, what it writes to the socket ends up in _sent */
    private void startBot(String... keysAndValues) throws Exception {
        _bot = SiteBotTestSupport.newBot();
        field(SiteBot.class, "_config").set(_bot, new SiteBotConfig(properties(keysAndValues)));
        field(SiteBot.class, "_nick").set(_bot, "drftpd");
        field(SiteBot.class, "_inputThread").set(_bot, new InputThread(_bot, new Socket(),
                new BufferedReader(new StringReader("")), new BufferedWriter(_sent)));
        // the limits of the bot with a clock that only moves when the test says so
        for (Field f : SiteBot.class.getDeclaredFields()) {
            if (f.getType() == RateLimiter.class) {
                f.setAccessible(true);
                RateLimiter limiter = (RateLimiter) f.get(_bot);
                f.set(_bot, new RateLimiter((int) field(RateLimiter.class, "_burst").get(limiter),
                        (long) field(RateLimiter.class, "_interval").get(limiter),
                        (int) field(RateLimiter.class, "_senderBurst").get(limiter),
                        (long) field(RateLimiter.class, "_senderInterval").get(limiter), _now::get));
            }
        }
    }

    /** @return the lines written to the socket since the last call */
    private List<String> sent() {
        List<String> lines = _sent.toString().lines().toList();
        _sent.getBuffer().setLength(0);
        return lines;
    }

    /** @return the lines added to the output queue since the last call */
    private List<String> queued() throws Exception {
        Queue queue = (Queue) field(SiteBot.class, "_outQueue").get(_bot);
        List<String> lines = new ArrayList<>();
        while (queue.hasNext()) {
            lines.add(queue.next());
        }
        return lines;
    }

    private void ctcp(String from, String target, String request) {
        _bot.handleLine(":" + from + " PRIVMSG " + target + " :\u0001" + request + "\u0001");
    }

    @Test
    public void ctcpAnsweredAtOnceByDefault() throws Exception {
        startBot();
        ctcp(ALICE, "drftpd", "VERSION");
        ctcp(ALICE, "drftpd", "PING 1766570000 123456");
        ctcp(ALICE, "drftpd", "TIME");
        ctcp(ALICE, "drftpd", "FINGER");
        List<String> sent = sent();
        assertEquals(4, sent.size(), sent.toString());
        assertTrue(sent.get(0).startsWith("NOTICE Alice :\u0001VERSION DrFTPD SiteBot "), sent.get(0));
        assertEquals("NOTICE Alice :\u0001PING 1766570000 123456\u0001", sent.get(1));
        assertTrue(sent.get(2).startsWith("NOTICE Alice :\u0001TIME "), sent.get(2));
        assertEquals("NOTICE Alice :\u0001FINGER You ought to be arrested for fingering a bot!\u0001", sent.get(3));
        // not through the queue, where a reply would wait behind the announces
        assertEquals(List.of(), queued());
        assertEquals(List.of(), _warnings);
    }

    @Test
    public void ctcpToAChannelAnsweredToTheSender() throws Exception {
        startBot();
        ctcp(ALICE, "#chan", "PING 1");
        assertEquals(List.of("NOTICE Alice :\u0001PING 1\u0001"), sent());
    }

    @Test
    public void ctcpAtANormalRateAlwaysAnswered() throws Exception {
        startBot();
        for (int i = 0; i < 100; i++) {
            ctcp(ALICE, "drftpd", "PING " + i);
            assertEquals(List.of("NOTICE Alice :\u0001PING " + i + "\u0001"), sent());
            _now.addAndGet(10_000);
        }
        assertEquals(List.of(), _warnings);
    }

    @Test
    public void manyCtcpFromOneSenderGetFewReplies() throws Exception {
        startBot();
        for (int i = 0; i < 1000; i++) {
            // another nick or user does not help
            ctcp("nick" + i + "!u" + i + "@alice.example.org", i % 2 == 0 ? "drftpd" : "#chan", "VERSION");
        }
        assertEquals(4, sent().size());
        assertEquals(List.of(), queued());
        // someone else still gets an answer
        ctcp("Bob!bob@bob.example.org", "drftpd", "PING 1");
        assertEquals(List.of("NOTICE Bob :\u0001PING 1\u0001"), sent());
        assertEquals(1, _warnings.size(), _warnings.toString());
    }

    @Test
    public void manyCtcpFromManySendersGetFewReplies() throws Exception {
        startBot();
        int replies = 0;
        // 60 seconds, 100 requests per second
        for (int i = 0; i < 6000; i++) {
            ctcp("n" + i + "!u" + i + "@host" + i + ".example.org", "drftpd", i % 2 == 0 ? "TIME" : "FINGER");
            replies += sent().size();
            _now.addAndGet(10);
        }
        // 5 at once and one per 3 seconds
        assertEquals(5 + 19, replies);
        assertEquals(1, _warnings.size(), _warnings.toString());
        assertTrue(_bot._ctcpLimiter.size() <= 20);
    }

    @Test
    public void longPingArgumentIsCut() throws Exception {
        startBot();
        ctcp(ALICE, "drftpd", "PING " + "x".repeat(80));
        ctcp(ALICE, "drftpd", "PING " + "x".repeat(400));
        String reply = "NOTICE Alice :\u0001PING " + "x".repeat(80) + "\u0001";
        assertEquals(List.of(reply, reply), sent());
    }

    @Test
    public void ctcpReplyOff() throws Exception {
        startBot("ctcp.reply", "false");
        for (String request : List.of("VERSION", "PING 1", "TIME", "FINGER")) {
            ctcp(ALICE, "drftpd", request);
            ctcp(ALICE, "#chan", request);
        }
        assertEquals(List.of(), sent());
        assertEquals(List.of(), queued());
        // the server's own PING is something else
        _bot.handleLine("PING :fake.ircd");
        assertEquals(List.of("PONG :fake.ircd"), sent());
    }

    @Test
    public void ctcpReplyValues() {
        assertTrue(new SiteBotConfig(new Properties()).getCTCPReply());
        assertTrue(new SiteBotConfig(properties("ctcp.reply", "")).getCTCPReply());
        assertTrue(new SiteBotConfig(properties("ctcp.reply", " True ")).getCTCPReply());
        assertFalse(new SiteBotConfig(properties("ctcp.reply", "FALSE ")).getCTCPReply());
        // a typo must not make the bot answer
        assertFalse(new SiteBotConfig(properties("ctcp.reply", "flase")).getCTCPReply());
    }

    @Test
    public void dccAndUnknownCtcpIgnored() throws Exception {
        startBot();
        for (String request : List.of("DCC CHAT chat 2130706433 5000", "DCC SEND file.txt 2130706433 5000 100",
                "DCC RESUME file.txt 5000 10", "CLIENTINFO", "USERINFO", "SOURCE", "XDCC LIST", "PING", "ACTION waves")) {
            ctcp(ALICE, "drftpd", request);
            ctcp(ALICE, "#chan", request);
        }
        assertEquals(List.of(), sent());
        assertEquals(List.of(), queued());
        assertEquals(List.of(), _warnings);
    }

    private void startBlowfishBot() throws Exception {
        startBot("blowfish.enable", "true", "blowfish.dh1080.enable", "true", "blowfish.dh1080.cbc", "true");
    }

    @Test
    public void dh1080ExchangeWorks() throws Exception {
        startBlowfishBot();
        DH1080 peer = new DH1080();
        _bot.handleLine(":" + ALICE + " NOTICE drftpd :DH1080_INIT " + peer.getPublicKey() + " CBC");
        checkFinished(peer, queued());
        assertEquals(List.of(), _warnings);
    }

    /** Checks the reply to a DH1080_INIT of Alice, and that the bot reads what she encrypts with the key */
    private void checkFinished(DH1080 peer, List<String> replies) {
        assertEquals(1, replies.size(), replies.toString());
        String[] parts = replies.get(0).split(" ");
        assertEquals(List.of("NOTICE", "Alice", ":DH1080_FINISH"), List.of(parts).subList(0, 3));
        assertEquals("CBC", parts[4]);
        BlowfishManager cipher = new BlowfishManager(peer.getSharedSecret(parts[3]), BlowfishManager.CBC);
        assertEquals("hello bot", _bot.getUserDetails("Alice", ALICE).getBlowCipher()
                .decryptLine(cipher.encrypt("hello bot")).text());
    }

    @Test
    public void manyDh1080InitsAreLimited() throws Exception {
        startBlowfishBot();
        String key = new DH1080().getPublicKey();
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":m" + i + "!m" + i + "@m.example.net NOTICE drftpd :DH1080_INIT " + key + " CBC");
        }
        assertEquals(3, queued().size());
        // Alice can still set her key
        DH1080 peer = new DH1080();
        _bot.handleLine(":" + ALICE + " NOTICE drftpd :DH1080_INIT " + peer.getPublicKey() + " CBC");
        checkFinished(peer, queued());
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":m" + i + "!m" + i + "@m" + i + ".example.net NOTICE drftpd :DH1080_INIT " + key + " CBC");
        }
        assertEquals(6, queued().size());
        assertEquals(1, _warnings.size(), _warnings.toString());
    }

    @Test
    public void exchangeStartedByTheBotWorksWhileOthersAreLimited() throws Exception {
        startBlowfishBot();
        String key = new DH1080().getPublicKey();
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":m" + i + "!m" + i + "@m" + i + ".example.net NOTICE drftpd :DH1080_INIT " + key + " CBC");
        }
        assertEquals(10, queued().size());
        _bot.initiateDH1080("Alice");
        List<String> init = queued();
        assertEquals(1, init.size());
        DH1080 peer = new DH1080();
        _bot.handleLine(":" + ALICE + " NOTICE drftpd :DH1080_FINISH " + peer.getPublicKey() + " CBC");
        BlowfishManager cipher = new BlowfishManager(peer.getSharedSecret(init.get(0).split(" ")[3]), BlowfishManager.CBC);
        assertEquals("hello bot", _bot.getUserDetails("Alice", ALICE).getBlowCipher()
                .decryptLine(cipher.encrypt("hello bot")).text());
    }

    @Test
    public void hintForUnencryptedMessagesIsLimited() throws Exception {
        startBlowfishBot();
        // unknown nicks get none
        _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :hello");
        assertEquals(List.of(), queued());
        _bot.getUserDetails("Alice", ALICE);
        _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :hello");
        assertEquals(List.of("PRIVMSG Alice :Use site command or DH1080 key-exchange to set a BlowfishManager key"
                + " before sending a private message"), queued());
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :hello");
        }
        assertEquals(2, queued().size());
        _now.addAndGet(20_000);
        _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :hello");
        assertEquals(1, queued().size());
    }

    private void withCommand() throws Exception {
        Properties ident = new Properties();
        ident.setProperty("input", "all");
        ident.setProperty("output", "source");
        HashMap<String, Properties> commands = new HashMap<>();
        commands.put("ident", ident);
        field(SiteBot.class, "_cmds").set(_bot, commands);
        field(SiteBot.class, "_pool").set(_bot, new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>()) {
            @Override
            public void execute(Runnable command) {
                _commandsRun++;
            }
        });
        _bot.getWriters().put("#chan", new OutputWriter(_bot, "#chan", null));
    }

    @Test
    public void privateCommandsOfUnlinkedUsersAreLimited() throws Exception {
        startBot();
        withCommand();
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :!ident alice pw");
        }
        assertEquals(5, _commandsRun);
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":m" + i + "!m" + i + "@m" + i + ".example.net PRIVMSG drftpd :!ident alice pw");
        }
        assertEquals(20, _commandsRun);
        assertEquals(1, _warnings.size(), _warnings.toString());
        assertFalse(_warnings.get(0).contains("pw"));
    }

    @Test
    public void otherCommandsAreNotLimited() throws Exception {
        TestUser alice = _um.add("alice", "secret");
        alice.getKeyedMap().setObject(UserManagement.IRCIDENT, SiteBotTestSupport.BOT_NAME + "|" + ALICE);
        startBot();
        withCommand();
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :!ident");
            _bot.handleLine(":Bob!bob@bob.example.org PRIVMSG #chan :!ident");
        }
        assertEquals(200, _commandsRun);
        assertEquals(List.of(), _warnings);
    }

    @Test
    public void invitesAreLimitedPerChannel() throws Exception {
        List<String> settings = new ArrayList<>(List.of("channel.autojoin", "true"));
        for (int i = 1; i <= 20; i++) {
            settings.addAll(List.of("channel." + i, "#c" + i, "channel." + i + ".perms", "*"));
        }
        startBot(settings.toArray(new String[0]));
        // ChanServ inviting to all channels at once
        for (int i = 1; i <= 20; i++) {
            _bot.handleLine(":ChanServ!services@services.example.org INVITE drftpd :#c" + i);
        }
        assertEquals(20, sent().size());
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":m" + i + "!m" + i + "@m.example.net INVITE drftpd :#c1");
        }
        assertEquals(List.of("JOIN #c1", "JOIN #c1"), sent());
        _now.addAndGet(10_000);
        _bot.handleLine(":" + ALICE + " INVITE drftpd :#C1");
        assertEquals(List.of("JOIN #c1"), sent());
    }

    private void linkAlice() {
        TestUser alice = _um.add("alice", "secret");
        alice.getKeyedMap().setObject(UserManagement.IRCIDENT, SiteBotTestSupport.BOT_NAME + "|" + ALICE);
    }

    /** Valid DH1080_INIT messages from many hosts, until the limit for all strangers is reached */
    private void useUpDh1080Limit() throws Exception {
        String key = new DH1080().getPublicKey();
        for (int i = 0; i < 20; i++) {
            _bot.handleLine(":m" + i + "!m@m" + i + ".example.net NOTICE drftpd :DH1080_INIT " + key + " CBC");
        }
        assertEquals(10, queued().size());
    }

    @Test
    public void linkedUserCanSetAKeyWhileStrangersAreLimited() throws Exception {
        linkAlice();
        startBlowfishBot();
        useUpDh1080Limit();
        String key = new DH1080().getPublicKey();
        _bot.handleLine(":Bob!bob@bob.example.org NOTICE drftpd :DH1080_INIT " + key + " CBC");
        assertEquals(List.of(), queued());
        DH1080 peer = new DH1080();
        _bot.handleLine(":" + ALICE + " NOTICE drftpd :DH1080_INIT " + peer.getPublicKey() + " CBC");
        checkFinished(peer, queued());
        // but within her own limit
        for (int i = 0; i < 20; i++) {
            _bot.handleLine(":" + ALICE + " NOTICE drftpd :DH1080_INIT " + key + " CBC");
        }
        assertEquals(2, queued().size());
    }

    @Test
    public void refusedDh1080InitsDoNotCount() throws Exception {
        startBlowfishBot();
        DH1080 peer = new DH1080();
        for (int i = 0; i < 20; i++) {
            _bot.handleLine(":" + ALICE + " NOTICE drftpd :DH1080_INIT " + peer.getPublicKey());
            _bot.handleLine(":" + ALICE + " NOTICE drftpd :DH1080_INIT tooshort CBC");
        }
        assertEquals(List.of(), queued());
        _bot.handleLine(":" + ALICE + " NOTICE drftpd :DH1080_INIT " + peer.getPublicKey() + " CBC");
        checkFinished(peer, queued());
    }

    @Test
    public void linkedUserGetsTheHintWhileStrangersAreLimited() throws Exception {
        linkAlice();
        startBlowfishBot();
        for (int i = 0; i < 20; i++) {
            String nick = "m" + i;
            _bot.getUserDetails(nick, nick + "!m@" + nick + ".example.net");
            _bot.handleLine(":" + nick + "!m@" + nick + ".example.net PRIVMSG drftpd :hello");
        }
        assertEquals(5, queued().size());
        _bot.getUserDetails("Alice", ALICE);
        _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :hello");
        assertEquals(1, queued().size());
    }

    @Test
    public void hostOverItsLimitCausesNoUserSearch() throws Exception {
        int[] searches = {0};
        startBlowfishBot();
        String key = new DH1080().getPublicKey();
        for (int i = 0; i < 3; i++) {
            _bot.handleLine(":a" + i + "!a" + i + "@m.example.net NOTICE drftpd :DH1080_INIT " + key + " CBC");
        }
        _um.onGetAllUsers = () -> searches[0]++;
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":b" + i + "!b" + i + "@m.example.net NOTICE drftpd :DH1080_INIT " + key + " CBC");
        }
        assertEquals(0, searches[0]);
        assertEquals(3, queued().size());
        startBot();
        withCommand();
        for (int i = 0; i < 5; i++) {
            _bot.handleLine(":a" + i + "!a" + i + "@m.example.net PRIVMSG drftpd :!ident alice pw");
        }
        searches[0] = 0;
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":b" + i + "!b" + i + "@m.example.net PRIVMSG drftpd :!ident alice pw");
        }
        assertEquals(0, searches[0]);
        assertEquals(5, _commandsRun);
    }

    @Test
    public void knownStrangerIsNotSearchedForEveryCommand() throws Exception {
        startBot();
        withCommand();
        int[] searches = {0};
        _um.onGetAllUsers = () -> searches[0]++;
        for (int i = 0; i < 50; i++) {
            _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :!ident alice pw");
            _now.addAndGet(5_000);
        }
        assertEquals(50, _commandsRun);
        // when the details were created, as before
        assertEquals(1, searches[0]);
    }

    @Test
    public void userWhoJustDidIdentIsNotLimitedWithStrangers() throws Exception {
        _um.add("alice", "secret");
        startBot();
        withCommand();
        _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :!ident alice secret");
        for (int i = 0; i < 100; i++) {
            _bot.handleLine(":m" + i + "!m@m" + i + ".example.net PRIVMSG drftpd :!ident alice pw");
        }
        assertEquals(20, _commandsRun);
        _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :!ident");
        assertEquals(20, _commandsRun);
        ServiceCommand session = new ServiceCommand(_bot, new ArrayList<>(), _bot.getUserDetails("Alice", ALICE), ALICE, null);
        new UserHandler().doIdent(new CommandRequest("ident", "alice secret", new DirectoryHandle("/"), null, session,
                new Properties()));
        for (int i = 0; i < 10; i++) {
            _bot.handleLine(":" + ALICE + " PRIVMSG drftpd :!ident");
        }
        assertEquals(30, _commandsRun);
    }

    @Test
    public void ipv6SendersAreCountedPerPrefix() throws Exception {
        startBot();
        for (int i = 1; i <= 20; i++) {
            ctcp("n" + i + "!u" + i + "@2001:db8:1:2::" + i, "drftpd", "TIME");
        }
        assertEquals(4, sent().size());
        assertEquals("irc.example.org", SiteBot.limitKey("IRC.Example.org"));
        assertEquals(SiteBot.limitKey("2001:db8:1:2:3::4"), SiteBot.limitKey("2001:DB8:1:2::"));
        assertNotEquals(SiteBot.limitKey("2001:db8:1:3::"), SiteBot.limitKey("2001:db8:1:2::"));
    }
}
