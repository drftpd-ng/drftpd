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
#include "check.h"

#include "plugins/raceannouncer.h"
#include "plugins/sitebot/announceconfig.h"
#include "plugins/sitebot/botconfig.h"
#include "plugins/sitebot/irctext.h"
#include "plugins/sitebot/limits.h"
#include "plugins/sysop.h"

using namespace drftpd;
using std::chrono::milliseconds;

namespace {

std::string hex(uint32_t a, uint32_t b) {
    char text[17];
    snprintf(text, sizeof text, "%08x%08x", a, b);
    return text;
}

void testFish() {
    // the vectors of Eric Young
    for (auto [key, left, right, expected] : {
                 std::tuple(std::string(8, '\0'), 0u, 0u, "4ef997456198dd78"),
                 {std::string(8, '\xff'), 0xffffffffu, 0xffffffffu, "51866fd5b85ecb8a"},
                 {std::string("\x01\x23\x45\x67\x89\xab\xcd\xef"), 0x11111111u, 0x11111111u, "61f9c3802281b096"}}) {
        Blowfish cipher(key);
        uint32_t l = left, r = right;
        cipher.encrypt(l, r);
        CHECK_EQUAL(hex(l, r), std::string(expected));
        cipher.decrypt(l, r);
        CHECK(l == left && r == right);
    }

    FishKey ecb("drftpd", FishKey::Ecb, false), cbc("drftpd", FishKey::Cbc, false), both("drftpd", FishKey::Cbc, true);
    auto read = [](const FishKey &key, const std::string &line) {
        auto text = key.decrypt(line);
        return text ? text->text + (text->isCut ? " (cut)" : "") : "nothing";
    };
    for (const std::string &text : {std::string("a"), std::string("12345678"), std::string("0123456789abcdef x"),
                                    std::string("\xc3\xa9t\xc3\xa9 \xe2\x82\xac")}) {
        CHECK_EQUAL(read(ecb, ecb.encrypt(text)), text);
        CHECK_EQUAL(read(cbc, cbc.encrypt(text)), text);
        CHECK_EQUAL(read(ecb, cbc.encrypt(text)), text);
        CHECK_EQUAL(read(cbc, ecb.encrypt(text)), std::string("nothing"));
        CHECK_EQUAL(read(both, ecb.encrypt(text)), text);
        CHECK_EQUAL(read(cbc, "mcps " + cbc.encrypt(text).substr(4)), text);
        CHECK_EQUAL(read(cbc, cbc.encrypt(text) + " [12:00]"), text);
        CHECK(cbc.encrypt(text) != cbc.encrypt(text));
    }
    const std::string text = "0123456789abcdefghijklmnopqrst", line = cbc.encrypt(text);
    CHECK_EQUAL(read(cbc, line.substr(0, line.size() - 2)), text);
    CHECK_EQUAL(read(cbc, line.substr(0, line.size() - 3)), std::string("0123456789abcdefghijklmn (cut)"));
    CHECK_EQUAL(read(cbc, line.substr(0, line.size() - 13)), std::string("0123456789abcdefghijklmn")); // at the end of a block
    const std::string old = ecb.encrypt(text);
    CHECK_EQUAL(read(ecb, old.substr(0, old.size() - 5)), std::string("0123456789abcdefghijklmn (cut)"));
    const std::string accent = ecb.encrypt("abcdefg\xc3\xa9xyz");
    CHECK_EQUAL(read(ecb, accent.substr(0, accent.size() - 1)), std::string("abcdefg (cut)"));
    for (const char *bad : {"+OK abc!efghijkl", "+OK short", "+OK *not!base64", "+OK *AAAA", "+OK ", "plain text", ""}) {
        CHECK_EQUAL(read(both, bad), std::string("nothing"));
    }
    for (size_t room : {40, 60, 100, 399}) { // as much as fits, and not more
        for (const FishKey *key : {&ecb, &cbc}) {
            size_t most = key->room(room);
            CHECK(key->encrypt(std::string(most, 'x')).size() <= room);
            CHECK(key->encrypt(std::string(most + 1, 'x')).size() > room);
        }
    }
    CHECK_THROWS(FishKey("", FishKey::Ecb, false), std::invalid_argument);
}

void testKeyExchange() {
    Dh1080 one, other;
    CHECK(Dh1080::isValid(one.publicKey()));
    CHECK(one.sharedKey(other.publicKey()) == other.sharedKey(one.publicKey()));
    CHECK(one.sharedKey(other.publicKey()).has_value());
    for (const char *bad : {"", "A", "AAAA", "!!!!"}) {
        CHECK(!Dh1080::isValid(bad));
        CHECK(!one.sharedKey(bad));
    }
    auto parse = [](const std::string &notice) {
        auto message = Dh1080::parse(notice);
        return message ? std::string(message->isInit ? "init " : "finish ") + message->publicKey + " " + message->mode : "";
    };
    CHECK_EQUAL(parse("DH1080_INIT key CBC"), std::string("init key CBC"));
    CHECK_EQUAL(parse("DH1080_FINISH key"), std::string("finish key "));
    CHECK_EQUAL(parse("DH1080_INIT_CBC key"), std::string("init key CBC"));
    CHECK_EQUAL(parse("DH1080_INIT_CBC key ECB"), std::string(""));
    CHECK_EQUAL(parse("DH1080_INIT"), std::string(""));
    CHECK_EQUAL(parse("DH1080_OTHER key"), std::string(""));

    Exchanges exchanges;
    auto first = exchanges.start("Nick");
    CHECK(first != nullptr);
    CHECK(exchanges.start("nick") == nullptr);
    CHECK(exchanges.finish("NICK") == first);
    CHECK(exchanges.finish("nick") == nullptr);
    CHECK(exchanges.start("nick") != nullptr);
    CHECK(exchanges.refuse("nick"));
    CHECK(!exchanges.refuse("nick"));
    CHECK(exchanges.start("nick") == nullptr);
    exchanges.cancel("nick");
    CHECK(exchanges.start("nick") != nullptr);
}

void testScram() {
    // RFC 7677, section 3
    const std::string nonce = "rOprNGfwEbeRWgbNEkqO", salt = "W22ZaJ0SNY7soEsUEjb6gQ==",
            challenge = "r=" + nonce + "%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,s=" + salt + ",i=4096",
            signature = "v=6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=";
    Scram scram(SaslMechanism::ScramSha256, "user", "pencil", nonce);
    CHECK_EQUAL(scram.first(), "n,,n=user,r=" + nonce);
    CHECK_THROWS(scram.verify(signature), std::runtime_error);
    CHECK_EQUAL(scram.final(challenge), "c=biws,r=" + nonce
            + "%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,p=dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=");
    scram.verify(signature);
    for (const std::string &bad : {std::string("v="), std::string("e=invalid-proof"), std::string(""),
                                   "v=" + std::string(43, 'A') + "="}) {
        CHECK_THROWS(scram.verify(bad), std::runtime_error);
    }
    // from Python; the name has the characters that are written in another way
    Scram longer(SaslMechanism::ScramSha512, "bot,=x", "p,=w d", "fyko+d2lbbFgONRv9qkxdawL");
    CHECK_EQUAL(longer.first(), std::string("n,,n=bot=2C=3Dx,r=fyko+d2lbbFgONRv9qkxdawL"));
    CHECK_EQUAL(longer.final("r=fyko+d2lbbFgONRv9qkxdawL3rfcNHYJY1ZVvWVs7j,s=ZHJmdHBkLXRlc3Qtc2FsdA==,i=10000"),
                std::string("c=biws,r=fyko+d2lbbFgONRv9qkxdawL3rfcNHYJY1ZVvWVs7j,p=ge01uKQn0O+7r4+PxOGQtfVdYDUviggvzWNXyU"
                            "DDCb3YW5AXIq2CsEgVGoFTCWw7V39jJEHBAsbnzAG7DbYCvg=="));
    longer.verify("v=fo21gdyCW14WWHUjOjCmggb/XZEw/7aulFI3kiHtlmtkvBu9duXH1ilMbkTZm6B4yo6cnlOJkIIX6IDx1m3Lyg==");
    for (const std::string &bad : {std::string(), std::string("r="), "r=other,s=" + salt + ",i=4096",
                                   "r=" + nonce + ",s=" + salt + ",i=4096", "r=" + nonce + "a b,s=" + salt + ",i=4096",
                                   "r=" + nonce + "x,s=,i=4096", "r=" + nonce + "x,s=!!!!,i=4096",
                                   "s=" + salt + ",r=" + nonce + "x,i=4096", "r=" + nonce + "x,s=" + salt,
                                   "m=ext,r=" + nonce + "x,s=" + salt + ",i=4096", "r=" + nonce + "x,s=" + salt + ",i=4095",
                                   "r=" + nonce + "x,s=" + salt + ",i=1000001", "r=" + nonce + "x,s=" + salt + ",i=04096"}) {
        CHECK_THROWS(Scram(SaslMechanism::ScramSha256, "user", "pencil", nonce).final(bad), std::runtime_error);
    }
}

/** What the bot answers to the lines of a server, and how it ends. */
std::string talk(Sasl &sasl, const std::vector<std::string> &lines) {
    std::string all = join(sasl.start(), "|");
    for (const std::string &line : lines) {
        if (auto answer = sasl.handle(IrcLine(line))) {
            all += (answer->empty() ? "" : "|") + join(*answer, "|");
        } else {
            all += "|(" + line + ")";
        }
    }
    return all + (sasl.isAuthenticated() ? " ok" : sasl.isAborted() ? " aborted" : sasl.isPending() ? " pending" : " without");
}

void testSasl() {
    auto plain = [](bool isRequired) { return Sasl(SaslMechanism::Plain, "drftpd", "s3cret", isRequired); };
    const std::vector<std::string> start{":s CAP * LS :multi-prefix sasl=PLAIN,EXTERNAL", ":s CAP * ACK :sasl",
                                         "AUTHENTICATE +"};
    auto with = [&](std::initializer_list<const char *> more) {
        std::vector<std::string> lines = start;
        lines.insert(lines.end(), more.begin(), more.end());
        return lines;
    };
    const std::string begin = "CAP LS 302|CAP REQ :sasl|AUTHENTICATE PLAIN|AUTHENTICATE " + base64(std::string("\0drftpd\0s3cret", 14));
    Sasl good = plain(true);
    CHECK_EQUAL(talk(good, with({":s 900 x x!y@z drftpd :hi", ":s 903 x :ok"})), begin + "|CAP END ok");
    Sasl wrong = plain(false);
    CHECK_EQUAL(talk(wrong, with({":s 904 x :no"})), begin + "|CAP END without");
    Sasl required = plain(true);
    CHECK_EQUAL(talk(required, with({":s 904 x :no"})), begin + " aborted");
    Sasl none = plain(false);
    CHECK_EQUAL(talk(none, {":s CAP * LS :multi-prefix"}), std::string("CAP LS 302|CAP END without"));
    Sasl old = plain(false);
    CHECK_EQUAL(talk(old, {":s 421 * CAP :Unknown command", ":s 001 x :hi"}), std::string("CAP LS 302|(:s 001 x :hi) without"));
    Sasl other = plain(false);
    CHECK_EQUAL(talk(other, {":s CAP * LS * :a b", ":s CAP * LS :sasl=EXTERNAL"}), std::string("CAP LS 302|CAP END without"));

    Sasl slow = plain(false);
    slow.start();
    CHECK_EQUAL(join(slow.timedOut(), "|"), std::string("CAP END"));
    slow.giveUp("closed");
    CHECK(slow.isAborted());
}

void testLines() {
    IrcLine line("@time=x :Nick!login@host PRIVMSG  #chan :hello  : world ");
    CHECK_EQUAL(line.nick + " " + line.login + " " + line.host + " " + line.command, std::string("Nick login host PRIVMSG"));
    CHECK_EQUAL(line.param(0) + "|" + line.last() + "|" + line.param(2), std::string("#chan|hello  : world |"));
    CHECK_EQUAL(IrcLine(":irc.example 001 bot :Welcome").nick, std::string("irc.example"));
    CHECK_EQUAL(IrcLine("ping :x").command, std::string("PING"));
    CHECK(IrcLine("").command.empty());
    CHECK(IrcLine(":").command.empty());

    CHECK_EQUAL(join(splitText("one two three", 8), "|"), std::string("one two|three"));
    CHECK_EQUAL(join(splitText("0123456789", 4), "|"), std::string("0123|4567|89"));
    CHECK_EQUAL(join(splitText("\xe2\x82\xac\xe2\x82\xac\xe2\x82\xac", 7), "|"),
                std::string("\xe2\x82\xac\xe2\x82\xac|\xe2\x82\xac"));
    CHECK_EQUAL(join(splitText("", 7), "|"), std::string(""));
    CHECK_EQUAL(oneLine(std::string("a\r\nQUIT\0b", 9), 100), std::string("a  QUITb"));
    CHECK_EQUAL(oneLine("ab\xe2\x82\xac", 4), std::string("ab"));

    CHECK_EQUAL(otherNick("bot", 10, 0), std::string("bot10"));
    CHECK_EQUAL(otherNick("test-drftpd", 2, 9), std::string("test-drf2"));
    CHECK_EQUAL(otherNick("test-drftpd", 10, 9), std::string("test-dr10"));
    CHECK_EQUAL(otherNick("test", 12, 2), std::string("t12"));
    CHECK_EQUAL(withHost("a!b@c", "d.e"), std::string("a!b@d.e"));
    CHECK_EQUAL(withHost("a!b@c", "x@d.e"), std::string("a!x@d.e"));
    CHECK_EQUAL(withHost("a!b@c", ":is now"), std::string("a!b@c"));

    CHECK_EQUAL(valueOf("bot|a!b@c,other|x", "bot"), std::string("a!b@c"));
    CHECK_EQUAL(valueOf("bot2|x,bot|key|cbc", "bot"), std::string("key|cbc"));
    CHECK_EQUAL(valueOf("", "bot"), std::string(""));
    CHECK_EQUAL(withValue("", "bot", "x"), std::string("bot|x"));
    CHECK_EQUAL(withValue("a|1,bot|2,c|3", "bot", "x|y"), std::string("a|1,bot|x|y,c|3"));
    CHECK_EQUAL(withValue("bot2|1", "bot", "x"), std::string("bot2|1,bot|x"));

    CHECK_EQUAL(Charset("ISO-8859-1").encode("\xc3\xa9\xe2\x82\xac"), std::string("\xe9?"));
    CHECK_EQUAL(Charset("latin1").decode("\xe9"), std::string("\xc3\xa9"));
    CHECK_EQUAL(Charset("").decode("a\xe9"), std::string("a\xef\xbf\xbd"));
    CHECK_THROWS(Charset("KOI8-R"), std::runtime_error);
}

void testLimits() {
    Clock::time_point now = Clock::now();
    auto accepted = [&](RateLimiter &limiter, const std::string &who, int requests) {
        int count = 0;
        for (int i = 0; i < requests; i++) {
            count += limiter.accept(who, now);
        }
        return count;
    };
    RateLimiter one(5, milliseconds(1000), 5, milliseconds(1000));
    CHECK_EQUAL(accepted(one, "a", 100), 5);
    now += milliseconds(999);
    CHECK(!one.accept("a", now));
    now += milliseconds(1);
    CHECK_EQUAL(accepted(one, "a", 100), 1);
    now += std::chrono::hours(1);
    CHECK_EQUAL(accepted(one, "a", 100), 5);

    RateLimiter two(5, milliseconds(1000), 3, milliseconds(10000));
    CHECK_EQUAL(accepted(two, "a", 100), 3);
    CHECK_EQUAL(accepted(two, "b", 100), 2);
    CHECK(two.refuses("a", now));
    CHECK(!two.refuses("c", now));
    CHECK_EQUAL(two.refusedToReport(now), 97 + 98 + 1);
    CHECK_EQUAL(accepted(two, "a", 1), 0);
    CHECK_EQUAL(two.refusedToReport(now), 0);
    now += std::chrono::minutes(1);
    CHECK_EQUAL(two.refusedToReport(now), 1);
    CHECK(two.accept("d", now));
    CHECK_EQUAL(two.size(), size_t(1));

    CHECK_EQUAL(limitKey("Host.Example.ORG"), std::string("host.example.org"));
    CHECK_EQUAL(limitKey("2001:db8:1:2:3::4"), limitKey("2001:0DB8:1:2:ffff::1"));
    CHECK(limitKey("2001:db8:1:2::4") != limitKey("2001:db8:1:3::4"));

    PasswordThrottle throttle;
    CHECK(throttle.reserve("a", now) && throttle.reserve("a", now) && throttle.reserve("a", now));
    CHECK(!throttle.reserve("a", now));
    CHECK(throttle.reserve("b", now));
    now += std::chrono::seconds(60);
    CHECK(throttle.reserve("a", now)); // the pause is two minutes now
    now += std::chrono::seconds(119);
    CHECK(!throttle.reserve("a", now));
    now += std::chrono::hours(2);
    CHECK(throttle.reserve("a", now));
    throttle.succeeded("a");
    CHECK(throttle.reserve("a", now) && throttle.reserve("a", now) && throttle.reserve("a", now));
    CHECK(!throttle.reserve("a", now));
    int warnings = 0;
    for (int i = 0; i < 20; i++) {
        warnings += throttle.failedFor("user", std::to_string(i), now);
    }
    CHECK_EQUAL(warnings, 1);
}

void testAnnounces() {
    const std::vector<std::string> channels{"#one", "#two"};
    auto sectionOf = [](const std::string &directory) -> std::optional<Section> {
        for (const char *name : {"MP3", "TV"}) {
            std::string path = std::string("/") + name;
            if (directory == path || directory.starts_with(path + "/")) {
                return Section{name, path, "4", path, false};
            }
        }
        return std::nullopt;
    };
    auto to = [&](const std::string &text, const std::string &type, const std::string &path) -> std::string {
        AnnounceConfig config(Properties::parse(text), channels);
        auto route = path.empty() ? config.route(type) : config.route(type, path, path.find(".mp3") == std::string::npos, sectionOf);
        return !route ? "none" : join(route->channels, ",") + " " + route->section + " " + route->path;
    };
    const std::string all = "default.section.1=*\ndefault.section.1.destination=public\ndefault.destination=#one\n";
    CHECK_EQUAL(to(all, "mkdir", "/MP3/Some-Release"), std::string("#one,#two MP3 Some-Release"));
    CHECK_EQUAL(to(all, "mkdir", "/MP3"), std::string("#one,#two / MP3"));
    CHECK_EQUAL(to(all, "mkdir", "/other/x"), std::string("#one,#two / other/x"));
    const std::string songs = all + "store.path.1=^.+\\\\.mp3$\nstore.path.1.destination=public\nstore.path.1.regex=true\n";
    CHECK_EQUAL(to(songs, "store", "/MP3/Some-Release/a.mp3"), std::string("#one,#two MP3 Some-Release/a.mp3"));
    CHECK_EQUAL(to(songs, "store", "/MP3/Some-Release/a.mp3.nfo"), std::string("none"));
    CHECK_EQUAL(to(all, "store", "/MP3/Some-Release/a.mp3"), std::string("none"));
    CHECK_EQUAL(to(all, "msgslave", ""), std::string("#one  "));
    CHECK_EQUAL(to(all + "msgslave.destination=null", "msgslave", ""), std::string("  "));
    CHECK_EQUAL(to(all + "mkdir.section.1=tv\nmkdir.section.1.destination=#TWO #three", "mkdir", "/TV/x"), std::string("#two tv x"));
    CHECK_EQUAL(to(all + "mkdir.section.1=TV\nmkdir.section.1.destination=#three", "mkdir", "/TV/x"),
                std::string("#one,#two TV x"));
    CHECK_EQUAL(to("mkdir.section.1=TV\nmkdir.section.1.destination=public", "mkdir", "/MP3/x"), std::string("none"));

    // the cases of the Java tests
    auto path = [&](const std::string &pattern, bool isRegex, const std::string &of) {
        std::string line = to("x.path.1=" + replaced(pattern, "\\", "\\\\") + "\nx.path.1.destination=#one\nx.path.1.displayname=S\nx.path.1.regex="
                              + (isRegex ? "true" : "false"), "x", of);
        return line == "none" ? line : line.substr(7);
    };
    CHECK_EQUAL(path("/MP3/****-****/*", false, "/MP3/2023-1027/Release-GRP"), std::string("Release-GRP"));
    CHECK_EQUAL(path("/MP3/*", false, "/MP3/Release-GRP"), std::string("Release-GRP"));
    CHECK_EQUAL(path("/MP3/[^/]+/(?<announce>[^/]+)/", true, "/MP3/2023-1027/Release-GRP"), std::string("Release-GRP"));
    CHECK_EQUAL(path("(?<truncate>/MP3)/.*", true, "/MP3/2023-1027/Release-GRP"), std::string("/2023-1027/Release-GRP"));
    CHECK_EQUAL(path("(?<truncate>/MP3/2023-1027)/?", true, "/MP3/2023-1027"), std::string("2023-1027"));
    CHECK_EQUAL(path("/MP3/(?<announce>[^/]*)/?.*", true, "/MP3/2023-1027"), std::string("2023-1027"));
    CHECK_EQUAL(path("/mp3/.*", true, "/MP3/x"), std::string("/MP3/x/"));
    CHECK_EQUAL(path("/TV/*", false, "/MP3/x"), std::string("none"));
}

void testConfig() {
    const std::string least = "bot.name=b\nnick=n\nuser=u\nserver.1.host=irc.example.org\nserver.1.port=6697\n";
    auto config = [&](const std::string &more) { return BotConfig(Properties::parse(least + more)); };
    BotConfig plain = config("");
    CHECK(plain.servers[0].trust() == IrcServer::Trust::Verified);
    CHECK(plain.answersCtcp && plain.queuesCommands && plain.takesOtherNick);
    CHECK_EQUAL(plain.sendDelay, int64_t(300));
    CHECK(config("server.1.use_ssl=false").servers[0].trust() == IrcServer::Trust::Plain);
    CHECK(config("server.1.ssl.verify=false").servers[0].trust() == IrcServer::Trust::Unverified);
    CHECK(config("server.1.ssl.verify=flase").servers[0].trust() == IrcServer::Trust::Verified);
    CHECK(config("server.1.ssl.fingerprint=x\nserver.1.ssl.verify=false").servers[0].trust() == IrcServer::Trust::Pinned);
    const std::string sasl = "server.1.sasl.username=a\nserver.1.sasl.password=b\n";
    CHECK(config(sasl + "server.1.ssl.verify=false").servers[0].trust() == IrcServer::Trust::Verified);
    CHECK(config(sasl).servers[0].usesSasl() && config(sasl).servers[0].saslProblem().empty());
    CHECK(!config(sasl + "server.1.use_ssl=false").servers[0].saslProblem().empty());
    CHECK(!config(sasl + "server.1.sasl.mechanism=X").servers[0].saslProblem().empty());
    CHECK(!config("server.1.sasl.mechanism=EXTERNAL").servers[0].saslProblem().empty());
    CHECK(!config("ctcp.reply=flase").answersCtcp);
    CHECK_THROWS(BotConfig(Properties::parse("nick=n")), std::runtime_error);
    CHECK_THROWS(config("commands.full=maybe"), std::runtime_error);
    BotConfig keys = config("channel.1=#a\nchannel.1.blowkey=cbc:k\nchannel.1.blowmode=ecb\nchannel.2=#b\nchannel.2.blowkey=k\n"
                            "channel.2.blowmode=ecb\nchannel.3=#c\nchannel.3.chankey=x");
    CHECK_EQUAL(keys.channels.size(), size_t(3));
    CHECK(keys.channel("#A")->mode == FishKey::Cbc && keys.channel("#A")->blowfishKey == "k");
    CHECK(keys.channel("#b")->mode == FishKey::Ecb);
    CHECK(!keys.channel("#d"));
    CHECK(config("").warnings().empty());
    CHECK_EQUAL(config("server.1.use_ssl=false\nserver.1.password=x").warnings().size(), size_t(1));
}

void testTexts() {
    using Kinds = std::vector<std::string>;
    CHECK(kindsOfTexts("a.MP3", "VBR") == (Kinds{"mp3.vbr", "mp3", "audio"}) && kindsOfTexts("a.mp3", "") == (Kinds{"mp3", "audio"}));
    CHECK(kindsOfTexts("a.r00", "") == Kinds{"rar"} && kindsOfTexts("a.r100", "") == Kinds{"rar"});
    CHECK(kindsOfTexts("a.rxx", "").empty() && kindsOfTexts("zip", "").empty() && kindsOfTexts("a.zip", "") == Kinds{"zip"});

    CHECK_EQUAL(Sysop::shown("CHPASS", "bob secret"), std::string("CHPASS bob"));
    CHECK_EQUAL(Sysop::shown("ADDUSER", "bob  secret *@*"), std::string("ADDUSER bob"));
    CHECK_EQUAL(Sysop::shown("ADDUSER", "bob"), std::string());
    CHECK_EQUAL(Sysop::shown("GADDUSER", "group bob secret"), std::string("GADDUSER group bob"));
    CHECK_EQUAL(Sysop::shown("PASSWD", "secret"), std::string("PASSWD ********"));
    CHECK_EQUAL(Sysop::shown("GIVE", "bob 1GB"), std::string("GIVE bob 1GB"));
}

} // namespace

void testSitebot() {
    testTexts();
    testFish();
    testKeyExchange();
    testScram();
    testSasl();
    testLines();
    testLimits();
    testAnnounces();
    testConfig();
}
