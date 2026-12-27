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
#include "json.h"
#include "permissions.h"
#include "selection.h"
#include "backup.h"
#include "doctor.h"
#include "text.h"
#include "vfs.h"

#include "../src/plugins/audiorules.h"
#include "../src/plugins/zipscript.h"
#include "sections.h"

#include <cstring>
#include <filesystem>
#include <fstream>
#include <unistd.h>

using namespace drftpd;

void testLookup(); // lookup_test.cpp
void testSitebot(); // sitebot_test.cpp
namespace fs = std::filesystem;

namespace {

/** A new directory below the one for temporary files, deleted at the end. */
struct TemporaryDirectory {
    TemporaryDirectory() {
        std::string name = (fs::temp_directory_path() / "drftpd-XXXXXX").string();
        path = mkdtemp(name.data());
    }
    ~TemporaryDirectory() { fs::remove_all(path); }
    std::string path;
};

void testBackup() {
    TemporaryDirectory directory;
    const fs::path data = fs::path(directory.path) / "userdata";
    CHECK_EQUAL(backupBeforeFirstStart(data.string()), std::string()); // a new site
    CHECK(fs::exists(data / "backup-6.0.txt"));
    fs::create_directories(data / "users/javabeans");
    fs::create_directories(data / "index");
    std::ofstream(data / "users/javabeans/bob.json") << "bob";
    std::ofstream(data / "nukebeans.json") << "nukes";
    CHECK_EQUAL(backupBeforeFirstStart(data.string()), std::string()); // not the first start

    fs::remove(data / "backup-6.0.txt");
    fs::create_directories(data / "backup-part/users"); // of a start that was interrupted
    fs::path copy = backupBeforeFirstStart(data.string());
    CHECK(copy.parent_path() == data && copy.filename().string().starts_with("backup-before-6.0-"));
    CHECK_EQUAL(fs::file_size(copy / "users/javabeans/bob.json"), size_t(3));
    CHECK(fs::exists(copy / "nukebeans.json") && !fs::exists(copy / "index") && !fs::exists(data / "backup-part"));
    CHECK((fs::status(copy).permissions() & (fs::perms::group_all | fs::perms::others_all)) == fs::perms::none);
    CHECK_EQUAL(backupBeforeFirstStart(data.string()), std::string());
    CHECK_THROWS(backupBeforeFirstStart((data / "nukebeans.json").string()), std::runtime_error);
}

void testDoctor() {
    const int64_t day = 24 * 60 * 60 * 1000;
    auto line = [&](int64_t now) { return checkValidity("x", {10 * day, 100 * day}, now * day).line(); };
    CHECK_EQUAL(line(9), std::string("FAIL tls: x is only valid from 1970-01-11, is the clock right?"));
    CHECK_EQUAL(line(10), std::string("OK   tls: x is valid until 1970-04-11"));
    CHECK_EQUAL(line(70), std::string("WARN tls: x expires on 1970-04-11"));
    CHECK_EQUAL(line(100), std::string("FAIL tls: x expired on 1970-04-11"));
    CHECK_EQUAL((Finding{Finding::Warn, "slaves", "a\r\nb"}).line(), std::string("WARN slaves: a  b"));
}

void testJson() {
    std::string text = "{\n  \"@type\": \"org.x.Y\",\n  \"a\": \"\\\"\\\\\\n\\u0001é\",\n  \"b\": -5,\n  \"c\": [\n    true,\n"
            "    null\n  ],\n  \"d\": {\n    \"@type\": \"[J\",\n    \"@items\": [\n      1,2\n    ]\n  },\n"
            "  \"e\": {\n    \"@type\": \"java.util.ArrayList\"\n  }\n}";
    Json json = Json::parse(text);
    CHECK_EQUAL(json.print(), text);
    CHECK_EQUAL(json.string("a"), std::string("\"\\\n\x01é"));
    CHECK_EQUAL(json.at("b").number(), -5);
    CHECK_EQUAL(json.at("d").items().size(), 2u);
    CHECK_EQUAL(json.at("e").items().size(), 0u);
    CHECK_EQUAL(Json::parse("\"\\ud83d\\ude00\"").text(), std::string("😀"));
    CHECK_EQUAL(Json::boxed("int", "7").number(), 7);
    Json shared = Json::parse("{\"a\":{\"@id\":1,\"x\":2},\"b\":{\"@ref\":1}}");
    CHECK_EQUAL(shared.at("b").at("x").number(), 2);
    for (const char *bad : {"", "{", "[1,]", "{\"a\" 1}", "\"a", "1 2", "{\"a\":{\"@ref\":3}}", "nope", "\"\\u12\""}) {
        CHECK_THROWS(Json::parse(bad), JsonError);
    }
    CHECK_THROWS(Json::parse(std::string(100000, '[')), JsonError);
}

void testPaths() {
    CHECK_EQUAL(resolvePath("/a/b", "../c/./d//e"), std::string("/a/c/d/e"));
    CHECK_EQUAL(resolvePath("/a", "/../.."), std::string("/"));
    CHECK_EQUAL(parentOf("/a"), std::string("/"));
    CHECK_EQUAL(parentOf("/a/b"), std::string("/a"));
    CHECK_EQUAL(nameOf("/a/b"), std::string("b"));
}

VfsError::Kind kindOf(const std::function<void()> &f) {
    try {
        f();
    } catch (const VfsError &e) {
        return e.kind;
    }
    return VfsError::Kind(-1);
}

struct TestTransfer : ActiveTransfer {
    TestTransfer(bool upload, std::string slave) : upload(upload), slave(std::move(slave)) {}
    void abort(const std::string &reason) override { aborted = reason; }
    bool isUpload() const override { return upload; }
    std::string slaveName() const override { return slave; }
    bool upload;
    std::string slave, aborted;
};

void testVfs() {
    TemporaryDirectory tmp;
    std::string root = tmp.path + "/vfs";
    {
        Vfs vfs(root, 60000);
        vfs.createDirectory("/a", "u", "g");
        vfs.createDirectory("/a/b", "u", "g");
        vfs.createFile("/a/b/One", "u", "g", "s1", 100);
        vfs.createFile("/a/two", "u", "g", "s2", 10);
        vfs.addSlave("/a/two", "s1");
        CHECK_EQUAL(vfs.get("/").size, 110);
        CHECK_EQUAL(vfs.get("/A/B/oNE").path, std::string("/a/b/One"));
        CHECK_EQUAL(vfs.slaveFileCount("/", "s1"), 2);
        CHECK_EQUAL(vfs.list("/a").size(), 2u);
        CHECK(kindOf([&] { vfs.createFile("/a/TWO", "u", "g", "s1"); }) == VfsError::Exists);
        CHECK(kindOf([&] { vfs.createFile("/x/y", "u", "g", "s1"); }) == VfsError::NotFound);
        CHECK(kindOf([&] { vfs.createFile("/a/.dirProperties", "u", "g", "s1"); }) == VfsError::Invalid);
        CHECK(kindOf([&] { vfs.createDirectory("/a/two/x", "u", "g"); }) == VfsError::Invalid);
        CHECK(kindOf([&] { vfs.rename("/a", "/a/b/c"); }) == VfsError::Invalid);
        CHECK(kindOf([&] { vfs.rename("/a/two", "/a/b"); }) == VfsError::Exists);
        CHECK(kindOf([&] { vfs.remove("/"); }) == VfsError::Invalid);
        vfs.createLink("/link", "/a/b", "u", "g");
        CHECK_EQUAL(vfs.get("/link/one").path, std::string("/a/b/One"));
        CHECK_EQUAL(vfs.follow("/link").path, std::string("/a/b"));
        CHECK_EQUAL(vfs.list("/link").size(), 1u);
        vfs.createLink("/l1", "/l2", "u", "g");
        vfs.createLink("/l2", "/l1", "u", "g");
        CHECK(kindOf([&] { vfs.follow("/l1"); }) == VfsError::NotFound);
        vfs.flush();
        vfs.rename("/a/b", "/B2");
        vfs.rename("/B2/one", "/B2/ONE");
        vfs.setMetadata("/B2/one", "org.x.P", "k", Json("v"));
        CHECK_EQUAL(vfs.get("/a").size, 10);
        CHECK_EQUAL(vfs.get("/").size, 110);
        CHECK_EQUAL(vfs.slaveFileCount("/a", "s1"), 1);
        vfs.removeSlave("/a/two", "s2");
        CHECK(vfs.find("/a/two").has_value());
        vfs.removeSlave("/a/two", "s1"); // the last one
        CHECK(!vfs.find("/a/two"));

        auto transfer = std::make_shared<TestTransfer>(true, "s1");
        Vfs::Ref file = vfs.createUpload("/up", "u", "g", "s1");
        CHECK(vfs.get("/up").uploading);
        vfs.transferStarted(file, transfer);
        CHECK(vfs.get("/up").uploading);
        vfs.rename("/up", "/a/up2");
        CHECK_EQUAL(vfs.pathOf(file), std::string("/a/up2"));
        vfs.uploadCompleted(file, 5, 77, 9);
        CHECK_EQUAL(vfs.get("/a").size, 5);
        vfs.remove("/a/up2");
        CHECK(!transfer->aborted.empty());
        CHECK_EQUAL(vfs.pathOf(file), std::string());
        vfs.transferEnded(file, transfer);
        vfs.uploadCompleted(file, 6, 77, 9);
        CHECK_EQUAL(vfs.get("/a").size, 0);
    }
    Vfs vfs(root, 60000); // read again
    CHECK_EQUAL(vfs.list("/").size(), 5u);
    Entry one = vfs.get("/b2/one");
    CHECK_EQUAL(one.name, std::string("ONE"));
    CHECK_EQUAL(one.size, 100);
    CHECK_EQUAL(one.slaves.size(), 1u);
    CHECK_EQUAL(vfs.metadata("/b2/one", "org.x.P", "k")->text(), std::string("v"));
    CHECK(!vfs.metadata("/b2/one", "org.x.P", "other"));
    CHECK_EQUAL(vfs.get("/").size, 100);
    CHECK_EQUAL(vfs.repair("/"), 0);
    // the names of what is in memory, at last of all of it
    vfs.readAll();
    CHECK(vfs.entryCount().second);
    CHECK_EQUAL(vfs.named("ONE").size(), 1u);
    CHECK_EQUAL(vfs.named("one").size(), 0u);
    const size_t before = vfs.entryCount().first;
    vfs.createDirectory("/n", "u", "g");
    for (int i = 0; i < 3000; i++) { // more than there are buckets
        vfs.createFile("/n/f" + std::to_string(i), "u", "g", "s1");
    }
    vfs.createDirectory("/n/sub", "u", "g");
    vfs.createFile("/n/sub/f7", "u", "g", "s1");
    CHECK_EQUAL(vfs.named("f7").size(), 2u);
    vfs.rename("/n/f7", "/n/g7");
    CHECK_EQUAL(vfs.named("f7").at(0).path, std::string("/n/sub/f7"));
    vfs.rename("/n/sub", "/n/sub2");
    CHECK_EQUAL(vfs.named("f7").at(0).path, std::string("/n/sub2/f7"));
    CHECK_EQUAL(vfs.named("g7").size(), 1u);
    vfs.remove("/n");
    CHECK_EQUAL(vfs.named("f7").size() + vfs.named("f2999").size(), 0u);
    CHECK_EQUAL(vfs.entryCount().first, before);
    // a rename of what is not read yet, then something new in its old place
    vfs.rename("/b2", "/a/moved");
    vfs.createDirectory("/b2", "u", "g");
    CHECK_EQUAL(vfs.get("/a/moved/one").size, 100);
    CHECK_EQUAL(vfs.list("/b2").size(), 0u);
    // damaged files
    vfs.flush();
    std::ofstream(root + "/b2/bad") << "{";
    std::ofstream(root + "/b2/.dirProperties") << "";
    Vfs damaged(root, 60000);
    CHECK_EQUAL(damaged.list("/b2").size(), 0u);
    CHECK_EQUAL(damaged.get("/b2").user, std::string("drftpd"));
}

void testRemerge() {
    TemporaryDirectory tmp;
    Vfs vfs(tmp.path + "/vfs", 60000);
    auto merge = [&](const std::string &slave, int64_t started, const std::string &path,
                     std::vector<Vfs::RemoteFile> files, int64_t time = 1000) {
        return vfs.remerge(path, std::move(files), time, slave, started, false);
    };
    int64_t started = vfs.remergeStarted("s1") + 1; // nothing below is "created after the start" by accident
    merge("s1", started, "/a/b", {{"f1", false, 5, 500}, {"f2", false, 6, 600}});
    merge("s1", started, "/a", {{"b", true, 0, 1000}});
    merge("s1", started, "/", {{"a", true, 0, 1000}});
    vfs.remergeEnded("s1");
    CHECK_EQUAL(vfs.get("/a/b/f1").lastModified, 500);
    CHECK_EQUAL(vfs.get("/a/b").lastModified, 1000);
    CHECK_EQUAL(vfs.get("/a").size, 11);
    CHECK_EQUAL(vfs.get("/a/b").user, std::string("drftpd"));

    // another slave with the same file, and one of another size
    auto result = merge("s2", 0, "/a/b", {{"F1", false, 5, 1}, {"f2", false, 7, 1}});
    CHECK_EQUAL(vfs.get("/a/b/f1").slaves.size(), 2u);
    CHECK_EQUAL(result.collisions.size(), 1u);
    CHECK_EQUAL(vfs.get("/a/b/f2").size, 6);
    // the file changed on its only slave
    merge("s1", 0, "/a/b", {{"f1", false, 5, 1}, {"f2", false, 9, 1}});
    CHECK_EQUAL(vfs.get("/a").size, 14);
    // files that are gone, and the directories that get empty
    merge("s1", 0, "/a/b", {{"f1", false, 5, 1}});
    CHECK(!vfs.find("/a/b/f2"));
    vfs.createDirectory("/empty", "u", "g");
    merge("s1", 0, "/", {});
    CHECK(vfs.find("/a/b/f1").has_value());
    merge("s2", 0, "/", {});
    CHECK(!vfs.find("/a"));
    CHECK(vfs.find("/empty").has_value());

    // what happens on the site while the slave sends its listings
    vfs.createDirectory("/d", "u", "g");
    vfs.createDirectory("/e", "u", "g");
    vfs.createFile("/d/old", "u", "g", "s1", 1);
    vfs.createFile("/d/gone", "u", "g", "s1", 1);
    started = vfs.remergeStarted("s1");
    vfs.rename("/d/old", "/e/new");
    vfs.remove("/d/gone");
    vfs.createFile("/d/fresh", "u", "g", "s1", 2);
    merge("s1", started, "/d", {{"old", false, 1, 1}, {"gone", false, 1, 1}});
    merge("s1", started, "/e", {});
    vfs.remergeEnded("s1");
    CHECK(!vfs.find("/d/old") && !vfs.find("/d/gone"));
    CHECK(vfs.find("/e/new").has_value() && vfs.find("/d/fresh").has_value());
    CHECK_EQUAL(vfs.repair("/"), 0);
    vfs.removeSlaveEverywhere("s1");
    CHECK(!vfs.find("/e"));
}

void testPasswords() {
    struct {
        PasswordFormat format;
        std::string password, stored; // written by the Java master
    } const vectors[] = {
            {PasswordFormat::Bcrypt, "drftpd",
             "$2a$05$sbHIQTvZ7LsBPt8zWFkgoONSLGYDX0lVE3hnxeKHB4G.VWGM4jgLe"},
            {PasswordFormat::Argon2, "drftpd",
             "$argon2id$v=19$m=4096,t=3,p=1$h17HOcGIopgy9NbFICoXwA$fsY1tB/eMKp9XLoZrdfEwMbocNn1lYrZDy/a4tIriik"},
            {PasswordFormat::Argon2, "drftpd",
             "$argon2id$v=19$m=128,t=2,p=4$T0ixQdrfiTCBwi6FHOD4xw$clf7/ZKObQzEgQsxI2yARmFMMBHKvuHRUrltt85KTesGb/Sb6MXXaonSRuqLKYZSHJiPVDutYr3EnkjBseZ816+Ps7aadTQctk7YfYp9PEs"},
            {PasswordFormat::Glftpd, "drftpd",
             "$16a4d488$4e0176aedbcf0077e28af198de5a2ecadcd5e0cc"},
            {PasswordFormat::Bcrypt, "pässwörd€",
             "$2a$05$/HG1DpkwS8OC.4vtKuO4P.ZPKRGtbk1QGPMht4vOBgS8eH2KRmzuy"},
            {PasswordFormat::Argon2, "pässwörd€",
             "$argon2id$v=19$m=4096,t=3,p=1$jTK4Gi4KKZKyGjNVafdAiQ$Iusv+b4FjamrxUWkUJFGCM0AFDsPfDmEZUvm62d6vi0"},
            {PasswordFormat::Argon2, "pässwörd€",
             "$argon2id$v=19$m=128,t=2,p=4$PbJOrQwAx7cuvPp3sqelyA$QOatrQVC3J5UrfkU6NREI2nFJghh5BvB7x5xHgtGMYfXP4mzNY5KB8DbpnI0E8Dt3wfH3ucnJmt7iJJsiLHtvkj+IgUOBsuNwchFepL9y7c"},
            {PasswordFormat::Glftpd, "pässwörd€",
             "$dd63295c$992364146fee3004e76e6d9d4845227e70ace2a9"},
            {PasswordFormat::Bcrypt, std::string(72, 'x'),
             "$2a$05$OnOHTPAliclF0BOtu9cSG.5A73rjsUzeu/3GyPVMFIRWjP.kRjWde"},
            {PasswordFormat::Argon2, std::string(72, 'x'),
             "$argon2id$v=19$m=4096,t=3,p=1$mBzNJl6cC/Wjdd9tytwcQQ$qjDQOgF8+fBMidbJq9ZwBpcdME800tvRmKiePS+S+HA"},
            {PasswordFormat::Argon2, std::string(72, 'x'),
             "$argon2id$v=19$m=128,t=2,p=4$c5LQ9sd55G3BfHSQJItqgA$usgq+bcGPD+niV8d5/eidzMpZkm3iBndZ3MKinXA5e25agbCPUF+XBdu3CAOzrHSIU/Jdso5lCTvAsYJhsr2IBkDKu9fExU7U2Vla35yDPY"},
            {PasswordFormat::Glftpd, std::string(72, 'x'),
             "$0f511e59$edc663fe4a8d766af234fba99de3223c3f478a84"}
    };
    for (const auto &v : vectors) {
        CHECK(checkPassword(v.format, v.stored, v.password));
        CHECK(!checkPassword(v.format, v.stored, v.password.substr(1)));
        CHECK(!checkPassword(v.format, v.stored, ""));
        CHECK(!checkPassword(v.format, v.stored.substr(0, v.stored.size() / 2), v.password));
    }
    for (const char *name : {"md5", "sha-256", "sha-512", "bcrypt", "argon2", "none"}) {
        PasswordFormat format = passwordFormat(name);
        std::string stored = encodePassword(format, "secret");
        CHECK(checkPassword(format, stored, "secret"));
        CHECK(!checkPassword(format, stored, "Secret"));
    }
    CHECK(!checkPassword(PasswordFormat::Bcrypt, "", ""));
    CHECK_EQUAL(fromLatin1(toLatin1("pässwörd")), std::string("pässwörd"));
}

void testPatterns() {
    const char *texts[] = {
            "", "a", "ab", "abc", "ABC", "aBC", "abcd", "aaaaaaaa", "aaab", "xx", "xy", "yx", "/pre/x", "/a/CD1/",
            "/a/DVD2", "file.nfo", "a.nfo.x", "é", "café", "a b", "A", "b", "cb", "AB-", "]", "a]b", "/x/y/z",
            ".*", "ababab", "aab", "e", "abbc", "_x"};
    // Two bits for each text, as java.util.regex has them: matches() and find().
    struct {
        const char *pattern, *expected;
    } const patterns[] = {
            {"[^\\p{ASCII}]", "00000000340000000"}, {"(?i)abc", "03f40000000000000"},
            {"a(?i)b|C", "0d544010040400510"}, {"^/pre/.*$", "000000c0000000000"},
            {"(a|ab)(c|bcd)(d*)", "030c0000000000000"}, {"(a+)+b", "0d04c000000000710"},
            {"a{2,3}?", "00014000000000100"}, {"a*+a", "00000000000000000"}, {"(?:ab)+", "0d044000000000d10"},
            {"(\\w)\\1", "00017000000000110"}, {"\\bx", "00001440400004000"}, {"\\Bx", "00001100000000004"},
            {"x(?=y)", "00000400000000000"}, {"x(?!y)", "00001140400004004"}, {"(?<=a)b", "05044000000000510"},
            {"(?<!a)b", "00000000013410010"}, {"[a-c&&[^b]]", "35154014450410510"},
            {"[\\w.-]+$", "3fffff47c1ff14ffc"}, {"\\.(nfo|sfv)$", "00000001000000000"},
            {"/(CD|DVD)[0-9]/?$", "00000014000000000"}, {"\\Q.*\\E", "00000000000003000"},
            {"[]a]", "351540144500d0510"}, {"[a\\]b]+", "3d17c0144534f0f10"}, {"(a?)*b", "0d04c000013410710"},
            {"x*", "d5557555555555554"}, {"(?i:A)b", "0d044000000000510"}, {"[^/]+/[^/]+$", "00000044000004000"},
            {"(ab|a)++b", "00000000000000010"}, {"\\p{Upper}{2}", "00500014000100000"},
            {"\\P{Alnum}", "000000557501d5004"}, {"^$", "c0000000000000000"},
            {"[a-z&&aeiou]", "351540554500105d0"}, {"é", "00000000340000000"}, {"\\x41", "0040000000c100000"},
            {"\\u00e9", "00000000340000000"}, {"(a*?)(b+?)c", "03040000000000030"}};
    for (const auto &p : patterns) {
        Pattern pattern(p.pattern);
        std::string bits, result;
        for (const char *text : texts) {
            bits += pattern.matches(text) ? '1' : '0';
            bits += pattern.find(text) ? '1' : '0';
        }
        bits.resize((bits.size() + 3) / 4 * 4, '0');
        for (size_t i = 0; i < bits.size(); i += 4) {
            result += "0123456789abcdef"[std::stoi(bits.substr(i, 4), nullptr, 2)];
        }
        CHECK_EQUAL(p.pattern + (" " + result), p.pattern + std::string(" ") + p.expected);
    }
    CHECK(Pattern::glob("/a[!b]*.x?").matches("/acd/e.xy"));
    CHECK(!Pattern::glob("/a[!b]*.x?").matches("/abd/e.xy"));
    CHECK(Pattern::glob("*").matches(std::string(5000, 'a')));
    CHECK_THROWS(Pattern("(a*)*(a*)*b").matches(std::string(200, 'a')), PatternError); // would take forever
    for (const char *bad : {"(", "[a", "a**", "*a", "\\p{Foo}", "a{3,1}", "\\", "x)"}) {
        CHECK_THROWS(Pattern(bad), PatternError);
    }
}

void testAccounts() {
    TemporaryDirectory tmp;
    Address home = *Address::parse("192.0.2.7"), away = *Address::parse("198.51.100.1");
    {
        Accounts accounts(tmp.path, PasswordFormat::Sha256, 60000);
        CHECK(accounts.user("drftpd")->isAdmin()); // of a new site
        accounts.createGroup("friends");
        accounts.createUser("anna", "friends", "one");
        CHECK_THROWS(accounts.createUser("anna", "friends", "two"), AccountError);
        for (const char *bad : {"", "../x", "a b", "a/b", ".."}) {
            CHECK_THROWS(accounts.createUser(bad, "friends", "x"), AccountError);
        }
        CHECK(accounts.checkPassword("anna", "one"));
        CHECK(!accounts.checkPassword("anna", "two"));
        CHECK(!accounts.checkPassword("nobody", "one"));
        CHECK(accounts.update("anna", [](User &u) {
            u.masks = {HostMask::parse("*@192.0.2.*"), HostMask::parse("me@198.51.100.0/24")};
            u.credits = 5;
            u.uploaded.add(1000, 1, 10);
            u.setText("tagline", "hällo");
        }));
        CHECK(!accounts.update("nobody", [](User &) {}));
        accounts.updateGroup("friends", [](Group &g) { g.admins.push_back("anna"); });
        CHECK(accounts.isGroupAdmin(*accounts.user("anna")));
        CHECK(!accounts.isGroupAdmin(*accounts.user("drftpd")));
        accounts.renameUser("anna", "berta");
        CHECK(!accounts.user("anna"));
    }
    Accounts accounts(tmp.path, PasswordFormat::Bcrypt, 60000);
    User user = *accounts.user("berta");
    CHECK_EQUAL(user.text("tagline"), std::string("hällo"));
    CHECK_EQUAL(user.credits, 5);
    CHECK(user.allows("*", home));
    CHECK(!user.allows("you", away));
    CHECK(user.allows("me", away));
    bool needsIdent = false;
    CHECK(accounts.knowsAddress(home, needsIdent) && !needsIdent);
    CHECK(accounts.knowsAddress(away, needsIdent) && needsIdent);
    CHECK(!accounts.knowsAddress(*Address::parse("203.0.113.1"), needsIdent));
    CHECK(accounts.isGroupAdmin(user)); // the rename reached the group
    CHECK(accounts.checkPassword("berta", "one"));
    CHECK(accounts.user("berta")->format == PasswordFormat::Bcrypt); // which brought it up to date
    CHECK(accounts.checkPassword("berta", "one"));

    tm newMonth{}; // 1 September 2025, a Monday
    newMonth.tm_mday = 1;
    newMonth.tm_mon = 8;
    newMonth.tm_year = 125;
    newMonth.tm_wday = 1;
    accounts.newHour(newMonth, true);
    user = *accounts.user("berta");
    CHECK_EQUAL(user.uploaded.bytes[TransferCounts::Day], 0);
    CHECK_EQUAL(user.uploaded.bytes[TransferCounts::Month], 0);
    CHECK_EQUAL(user.uploaded.bytes[TransferCounts::All], 1000);

    accounts.setDeleted("berta", true);
    CHECK(accounts.user("berta")->isDeleted());
    accounts.setDeleted("berta", false);
    accounts.removeUser("berta");
    CHECK(!accounts.user("berta"));
}

void testText() {
    CHECK_EQUAL(formatBytes(999), "999B");
    CHECK_EQUAL(formatBytes(1536000000), "1.5GB");
    CHECK_EQUAL(formatDuration(1500), "1.5s");
    CHECK_EQUAL(formatDuration(252000), "4m 12s");
    CHECK_EQUAL(formatDuration(3660000), "1h  1m");
    CHECK_EQUAL(formatChecksum(0xAB), "000000ab");
    CHECK_EQUAL(formatTime(-1, "%Y-%m-%d", true), "1969-12-31");
    CHECK_THROWS(parseDate("2026-13-01"), std::invalid_argument);
    const Values values{{"a", "äbc"}, {"n", "7"}};
    CHECK_EQUAL(fillTemplate("[${a}] [${a,5}] [${a,-5}] [${a,5.2}] ${n}", values), "[äbc] [  äbc] [äbc  ] [äb] 7");
}

void testSelection() {
    auto candidate = [](const char *name, int64_t speed, int64_t free, int64_t last) {
        Candidate c;
        c.name = name;
        c.status.free = free;
        c.status.uploadSpeed = speed;
        c.lastTransfer = last;
        return c;
    };
    const int64_t GB = 1000000000;
    std::vector<Candidate> candidates{candidate("busy", 50000000, 900 * GB, 1), candidate("full", 0, 1000, 2),
            candidate("free", 0, 900 * GB, 3), candidate("rested", 0, 900 * GB, 2)};
    auto best = [&](const char *settings, const char *path = "/x/y") {
        Selection selection(Properties::parse(settings), Selection::builtIn());
        int index = selection.best(candidates, {Direction::Upload, path});
        return index < 0 ? std::string("none") : candidates[size_t(index)].name;
    };
    CHECK_EQUAL(best("1.filter=bandwidth\n1.multiplier=1\n2.filter=minfreespace\n2.multiplier=0\n"
                     "2.minfreespace=1GB\n3.filter=cycle\n"), "rested");
    CHECK_EQUAL(best("1.filter=minfreespace\n1.multiplier=0\n1.minfreespace=2TB\n"), "none");
    CHECK_EQUAL(best("1.filter=matchdir\n1.assign=full+100\n1.match=/x/*\n"), "full");
    CHECK_EQUAL(best("1.filter=matchdir\n1.assign=busy+100\n1.match=/x/*\n2.filter=cycle\n", "/z"), "busy");
    CHECK_THROWS(best("1.filter=nix\n"), std::runtime_error);
    CHECK_THROWS(parseMultiplier("x"), std::exception);
}

void testPermissions() {
    TemporaryDirectory tmp;
    Accounts accounts(tmp.path, PasswordFormat::Plain, 60000);
    accounts.createGroup("friends");
    accounts.createUser("anna", "friends", "one");
    accounts.update("anna", [](User &u) { u.setRatio(3); });
    User admin = *accounts.user("drftpd"), anna = *accounts.user("anna");
    auto permissions = Permissions::parse("# a comment\n"
                                          "max_users 20 3\n"
                                          "exempt =siteop\n"
                                          "upload /closed/* =siteop\n"
                                          "upload * *\n"
                                          "download /own/* -anna\n"
                                          "download * !=friends *\n"
                                          "uploadex [^\\p{ASCII}] !*\n"
                                          "privpath /secret/ =siteop\n"
                                          "hideinwho /quiet/* *\n"
                                          "userrejectinsecure !=siteop *\n"
                                          "creditloss /cheap/* 0.5 *\n"
                                          "creditloss * 2 *\n",
                                          "perms.conf");
    CHECK_EQUAL(permissions->maxUsers, 20);
    CHECK_EQUAL(permissions->maxExempt, 3);
    CHECK(permissions->exempt->allows(&admin, accounts));
    CHECK(!permissions->exempt->allows(&anna, accounts));
    auto may = [&](const char *type, const User &user, const char *path) {
        return bool(permissions->check(type, user, accounts, path, false));
    };
    CHECK(may("upload", anna, "/open/x"));
    CHECK(!may("upload", anna, "/closed/x"));
    CHECK(may("upload", admin, "/closed/x"));
    CHECK(!may("upload", admin, "/open/é"));
    CHECK(may("download", anna, "/own/x"));
    CHECK(!may("download", admin, "/own/x"));
    CHECK(!may("download", anna, "/open/x"));
    CHECK(may("download", admin, "/open/x"));
    CHECK(permissions->isHidden(&anna, accounts, "/secret", true));
    CHECK(permissions->isHidden(&anna, accounts, "/secret/a/b", false));
    CHECK(!permissions->isHidden(&admin, accounts, "/secret/a/b", false));
    CHECK(!permissions->isHidden(&anna, accounts, "/secrets", true));
    CHECK(permissions->checkPath("hideinwho", &anna, accounts, "/quiet/x"));
    CHECK(!permissions->checkPath("hideinwho", &anna, accounts, "/loud"));
    CHECK(permissions->checkUser("userrejectinsecure", &anna, accounts));
    CHECK(!permissions->checkUser("userrejectinsecure", &admin, accounts));
    CHECK(!permissions->checkUser("userrejectsecure", &anna, accounts));
    CHECK_EQUAL(permissions->creditLoss(anna, accounts, "/cheap/x"), 0.5);
    CHECK_EQUAL(permissions->creditLoss(anna, accounts, "/dear/x"), 2.0);
    for (const char *bad : {"upload", "max_users x y", "uploadex [ *"}) {
        CHECK_THROWS(Permissions::parse(bad, "perms.conf"), std::runtime_error);
    }
}

/** DRFTPD_TEST_SITE: the userdata of a 5.0 site. All its files must come out as they were. */
void testSiteData() {
    const char *site = getenv("DRFTPD_TEST_SITE");
    if (!site) {
        return;
    }
    int files = 0;
    for (const auto &file : fs::recursive_directory_iterator(site)) {
        std::string path = file.path().string();
        if (file.is_regular_file() && path.find("/index") == std::string::npos) {
            std::string text = readFile(path);
            CHECK_EQUAL(Json::parse(text).print(), text);
            files++;
        }
    }
    TemporaryDirectory tmp;
    fs::copy(std::string(site) + "/vfs", tmp.path + "/vfs", fs::copy_options::recursive);
    int entries = 0;
    {
        Vfs vfs(tmp.path + "/vfs", 60000);
        std::function<void(const std::string &)> rewrite = [&](const std::string &path) {
            for (const Entry &e : vfs.list(path)) {
                vfs.setOwner(e.path, e.user, "");
                entries++;
                if (e.isDirectory()) {
                    rewrite(e.path);
                }
            }
        };
        rewrite("/");
    }
    for (const auto &file : fs::recursive_directory_iterator(std::string(site) + "/vfs")) {
        if (file.is_regular_file()) {
            std::string path = file.path().string().substr(strlen(site));
            Json before = Json::parse(readFile(file.path().string())), after = Json::parse(readFile(tmp.path + path));
            for (auto json : {&before, &after}) { // an unknown checksum or time is written as 0 now
                Metadata keyed = Metadata::fromJson(json->at("_keyedMap"));
                for (const char *key : {"checksum", "xfertime"}) {
                    static const std::string owner = "org.drftpd.master.vfs.VirtualFileSystemFile";
                    auto value = keyed.remove(owner, key);
                    keyed.set(owner, key, value.value_or(Json(int64_t(0))));
                }
                json->set("_keyedMap", keyed.toJson());
            }
            CHECK_EQUAL(after.print(), before.print());
        }
    }
    printf("%d files and %d entries of a site compared\n", files, entries);
}

void testSections() {
    tm time{};
    time.tm_year = 126, time.tm_mon = 0, time.tm_mday = 4, time.tm_wday = 0, time.tm_yday = 3; // a Sunday
    time.tm_hour = 15;
    CHECK_EQUAL(DatePattern("MMdd", false).format(time), "0104");
    CHECK_EQUAL(DatePattern("yyyy-MM-dd'T'HH", false).format(time), "2026-01-04T15");
    CHECK_EQUAL(DatePattern("yy.M.d EEE MMMM", false).format(time), "26.1.4 Sun January");
    CHECK_EQUAL(DatePattern("YYYY-ww", false).format(time), "2026-02");
    CHECK_EQUAL(DatePattern("YYYY-ww", true).format(time), "2026-01");
    CHECK_THROWS(DatePattern("yyyy-bb", false), std::runtime_error);

    TemporaryDirectory directory;
    fs::create_directory(directory.path + "/config");
    std::ofstream(directory.path + "/config/sections.conf")
            << "make.section.dirs=true\n1.name=APPS\n1.path=/APPS\n1.color=4\n2.name=MP3\n2.path=/APPS/MP3\n"
               "2.type=dated\n2.dated=yyyy\n2.now=-today\n";
    setenv("DRFTPD_CONFIG_PATH", directory.path.c_str(), 1);
    auto sections = Sections::load(Properties::parse("sectionmanager=org.drftpd.master.sections.conf.SectionManager"));
    CHECK_EQUAL(sections->of("/APPS/x/y")->name, "APPS");
    CHECK_EQUAL(sections->of("/APPS/MP3/2026/x")->name, "MP3");
    CHECK_EQUAL(sections->of("/APPS/MP3s")->name, "APPS");
    CHECK(sections->of("/APPS/MP3")->current.starts_with("/APPS/MP3/20"));
    CHECK(!sections->of("/other"));
    std::ofstream(directory.path + "/config/sections.conf") << "1.name=A\n1.path=/A\n1.type=wrong\n";
    CHECK_THROWS(Sections::load(Properties::parse("sectionmanager=org.drftpd.master.sections.conf.SectionManager")),
                 std::runtime_error);
    unsetenv("DRFTPD_CONFIG_PATH");
    auto topDirectories = Sections::load(Properties());
    CHECK_EQUAL(topDirectories->of("/TV/a/b")->path, "/TV");
    CHECK(!topDirectories->of("/"));
}

void testZipscript() {
    const Properties config = Properties::parse(
            "MP3.audio.enabled=true\nMP3.audio.action=delete\nMP3.audio.banned.genres=Pop, Rock\n"
            "MP3.audio.allowed.years=1990-1999, 2005, wrong\nMP3.audio.allowed.bitrates=192, 320\n"
            "hideuser.enabled=true\nhideuser.users=bob\nhideuser.groups=staff\nhideuser.sections=TV MP3\n");
    CHECK(!AudioRules::load(config, "TV"));
    CHECK(!AudioRules::load(config, ""));
    auto rules = AudioRules::load(config, "MP3");
    CHECK(rules && rules->deletes());
    CHECK_EQUAL(rules->problems("Metal", "1995-03-01", 320).size(), 0u);
    CHECK_EQUAL(rules->problems("Metal", "2005", 0).size(), 0u);
    CHECK_EQUAL(rules->problems("rock", "2000", 128).size(), 3u);
    CHECK_EQUAL(rules->problems("", "", 192).size(), 1u);
    CHECK_EQUAL(AudioRules::releaseOf("/MP3/rel/CD1/a.mp3", "/MP3"), "/MP3/rel");
    CHECK_EQUAL(AudioRules::releaseOf("/MP3/a.mp3", "/MP3"), "");

    RaceNames names(config);
    CHECK_EQUAL(names.user("Bob", "x", "TV"), "Anonymous");
    CHECK_EQUAL(names.user("ann", "Staff", "tv"), "Anonymous");
    CHECK_EQUAL(names.user("bob", "x", "APPS"), "bob");
    CHECK_EQUAL(names.group("x", "TV"), "x");
    CHECK_EQUAL(names.groupOf("bob", "x", "TV"), "Anonymous");

    CHECK_EQUAL((Diz{2, "UmVsIOkgWzEvMl0="}).text(), "Rel é [1/2]");
    CHECK_EQUAL(percentOf(1, 3), 33);
    CHECK_EQUAL(percentOf(1, 0), 0);
    CHECK(hasExtension("a.SFV", ".sfv") && !hasExtension("sfv", ".sfv"));
    CHECK_EQUAL((Racer{"a", 1, 3000, 1500}).speed(), 2000);
}

} // namespace

int main() {
    testLookup();
    testSitebot();
    testBackup();
    testDoctor();
    testJson();
    testPaths();
    testVfs();
    testRemerge();
    testPasswords();
    testPatterns();
    testAccounts();
    testPermissions();
    testText();
    testSelection();
    testSections();
    testZipscript();
    testSiteData();
    std::cout << checks << " checks, " << failures << " failed\n";
    return failures ? 1 : 0;
}
