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

#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <random>
#include <unistd.h>

#include <zlib.h>

#include "crc32.h"
#include "javastream.h"
#include "messages.h"
#include "net.h"
#include "storage.h"
#include "util.h"
#include "zipscript.h"

using namespace drftpd;
namespace fs = std::filesystem;

namespace {

void writeFile(const fs::path &file, const std::string &text) {
    fs::create_directories(file.parent_path());
    std::ofstream(file, std::ios::binary) << text;
}

ErrorKind kindOf(const std::function<void()> &action) {
    try {
        action();
    } catch (const SlaveError &e) {
        return e.kind;
    }
    ++failures;
    std::cerr << "no SlaveError was thrown\n";
    return ErrorKind::Other;
}

void testText() {
    CHECK_EQUAL(trim(" \ta b\r\n"), std::string("a b"));
    CHECK_EQUAL(parseLong("-42"), int64_t(-42));
    CHECK_THROWS(parseLong("42x"), std::invalid_argument);
    CHECK_THROWS(parseLong(""), std::invalid_argument);
    CHECK_THROWS(parseLong("99999999999999999999"), std::invalid_argument);
    CHECK(isValidUtf8("stra\xC3\x9F"
                      "e"));
    CHECK(!isValidUtf8("\xC3"));
    CHECK(!isValidUtf8("\xC0\x80"));     // overlong
    CHECK(!isValidUtf8("\xED\xA0\x80")); // half of a surrogate pair
    CHECK_EQUAL(compareIgnoreCase("ALPHA", "alpha"), 0);
    CHECK(compareIgnoreCase("alpha", "Beta") < 0);
    CHECK(compareIgnoreCase("a", "ab") < 0);
    CHECK_EQUAL(compareIgnoreCase("\xC3\x84", "\xC3\xA4"), 0); // A umlaut
    CHECK(compareIgnoreCase("Z", "_") > 0);                    // compared in lower case, as Java does
}

void testProperties() {
    Properties p = Properties::parse("# comment\n! comment\na=1\n b : two words \nc\\ d=x\\ty\nlong=one,\\\n   two\n"
                                     "u=\\u00e9\nlist.1=x\nlist.2=y\nlist.4=z\nempty=\nyes=TRUE\r\nlast=no newline");
    CHECK_EQUAL(p.get("a", ""), std::string("1"));
    CHECK_EQUAL(p.get("b", ""), std::string("two words "));
    CHECK_EQUAL(p.get("c d", ""), std::string("x\ty"));
    CHECK_EQUAL(p.get("long", ""), std::string("one,two"));
    CHECK_EQUAL(p.get("u", ""), std::string("\xC3\xA9"));
    CHECK_EQUAL(p.list("list").size(), size_t(2));
    CHECK_EQUAL(p.get("empty", "x"), std::string());
    CHECK_EQUAL(p.get("last", ""), std::string("no newline"));
    CHECK(p.isTrue("yes", false));
    CHECK_THROWS(p.require("missing"), std::runtime_error);
}

void testCrc32() {
    CHECK_EQUAL(crc32(0, "123456789", 9), 0xCBF43926u);
    std::mt19937 random(1);
    std::string data(70000, '\0');
    for (char &c : data) {
        c = char(random());
    }
    for (int i = 0; i < 2000; ++i) {
        const size_t from = random() % 100;
        const size_t length = i < 1000 ? random() % 300 : random() % (data.size() - from);
        const auto start = uint32_t(random());
        CHECK_EQUAL(drftpd::crc32(start, data.data() + from, length),
                    uint32_t(::crc32(start, reinterpret_cast<const Bytef *>(data.data()) + from, uInt(length))));
    }
}

void testAddresses() {
    CHECK_EQUAL(Address::parse("192.0.2.1")->text(), std::string("192.0.2.1"));
    CHECK_EQUAL(Address::parse("::ffff:192.0.2.1")->text(), std::string("192.0.2.1"));
    CHECK_EQUAL(Address::parse("2001:DB8::1")->longText(), std::string("2001:db8:0:0:0:0:0:1"));
    CHECK(!Address::parse("192.0.2"));
    CHECK(!Address::parse("host.example"));
    CHECK(Address::parse("192.0.2.77")->inNetwork("192.0.2.64/27"));
    CHECK(!Address::parse("192.0.2.97")->inNetwork("192.0.2.64/27"));
    CHECK(Address::parse("2001:db8:1::5")->inNetwork("2001:db8::/32"));
    CHECK(!Address::parse("192.0.2.1")->inNetwork("2001:db8::/32"));
    CHECK(globMatches("*.rar", "A.RAR", true));
    CHECK(!globMatches("*.rar", "a.rar.x", true));
    CHECK(globMatches("a?c*", "abcdef", false));
    CHECK(hostMaskMatches("*@192.0.2.*", *Address::parse("192.0.2.9")));
    CHECK(!hostMaskMatches("*@192.0.2.*", *Address::parse("192.0.3.9")));
}

void testSfv() {
    SfvInfo sfv = parseSfv("; made by hand\r\nfile.r00 cbf43926\r\nwith space.r01   0000ABCD\r\nnot an entry\r\n");
    CHECK_EQUAL(sfv.entries.size(), size_t(2));
    CHECK_EQUAL(sfv.entries["FILE.R00"], int64_t(0xCBF43926));
    CHECK_EQUAL(sfv.entries["with space.r01"], int64_t(0xABCD));
    CHECK_EQUAL(findSfvProblem("file.r00 cbf43926\n"), std::string());
    CHECK(!findSfvProblem("file.r00 xyz\n").empty());
    CHECK_EQUAL(dizTotal("group [01/12] text"), 12);
    CHECK_EQUAL(dizTotal("no disks"), 0);
}

void testMessageLimits() {
    // each input is a broken or a hostile stream: the reader must refuse it and not crash or allocate much
    auto read = [](std::string bytes) {
        size_t pos = 0;
        java::Reader reader([&](char *to, size_t n) {
            if (bytes.size() - pos < n) {
                throw java::ProtocolError("end of the stream");
            }
            memcpy(to, bytes.data() + pos, n);
            pos += n;
        });
        reader.header();
        return reader.message();
    };
    CHECK_EQUAL(read(java::STREAM_HEADER + std::string("\x74\0\3abc", 6))->text, std::string("abc"));
    CHECK_THROWS(read("GET / HTTP/1.1\r\n\r\n"), java::ProtocolError);
    CHECK_THROWS(read(java::STREAM_HEADER + std::string("\x74\0\x09" "abc", 6)), java::ProtocolError);
    CHECK_THROWS(read(java::STREAM_HEADER + std::string("\x71\0\x7e\0\5", 5)), java::ProtocolError);

    // every message of the slave, cut off anywhere or with one byte changed, is refused or read, never a crash
    const std::string good = java::STREAM_HEADER
            + message::remerge("/a", {{"x", false, 1, 2}, {"y", true, 3, 0}}, 4);
    std::mt19937 random(2);
    for (size_t i = 0; i < good.size() * 20; ++i) {
        std::string bad = good;
        if (i < good.size()) {
            bad.resize(i);
        } else {
            bad[random() % bad.size()] = char(random());
        }
        ++checks;
        try {
            read(bad);
        } catch (const java::ProtocolError &) {
        }
    }
}

void testStorage(const fs::path &base) {
    Properties conf;
    conf.set("slave.root.1", (base / "one").string());
    conf.set("slave.root.2", (base / "two").string());
    writeFile(base / "one/dir/a.txt", "first");
    writeFile(base / "two/dir/B.txt", "second");
    writeFile(base / "two/dir/sub/c", "third");
    writeFile(base / "outside", "keep me");
    fs::create_directory_symlink(base, base / "one/dir/link");
    Storage storage(conf);

    CHECK(storage.exists("/dir/a.txt"));
    CHECK_EQUAL(storage.find("/dir/B.txt"), (base / "two//dir/B.txt").string());
    CHECK_EQUAL(storage.checksum("/dir/a.txt"), crc32(0, "first", 5));
    CHECK(kindOf([&] { storage.find("/dir/none"); }) == ErrorKind::FileNotFound);
    CHECK_THROWS(checkPath("/dir/../../outside"), SlaveError);
    CHECK_THROWS(checkPath(std::string("/dir\0x", 6)), SlaveError);
    checkPath("/dir/..name../x");

    DirectoryTree tree;
    storage.walk("", tree, [] { return false; }, [](const std::string &) {});
    CHECK_EQUAL(tree.count("/dir/sub"), size_t(1));
    CHECK_EQUAL(tree["/dir"].entries.count("b.TXT"), size_t(1));
    CHECK_EQUAL(tree["/dir"].entries.begin()->first, std::string("a.txt"));

    std::string physical;
    const int fd = storage.create("/new/file", physical);
    CHECK(fd >= 0);
    CHECK_EQUAL(ssize_t(write(fd, "xy", 2)), ssize_t(2));
    close(fd);
    CHECK(kindOf([&] { storage.create("/new/file", physical); }) == ErrorKind::FileExists);

    storage.rename("/dir/sub", "/moved", "inner");
    CHECK(storage.exists("/moved/inner/c"));
    CHECK(!storage.exists("/dir/sub/c"));

    storage.remove("/dir"); // both roots; what the link points at must stay
    CHECK(!storage.exists("/dir"));
    CHECK(fs::exists(base / "outside"));
}

} // namespace

int main() {
    std::string pattern = (fs::temp_directory_path() / "drftpd-test-XXXXXX").string();
    if (!mkdtemp(pattern.data())) {
        std::cerr << "no temporary directory\n";
        return 2;
    }
    logOpen(pattern + "/test.log", LogLevel::Error);
    writeFile(pattern + "/config/diskselection.conf", "");
    setenv("DRFTPD_CONFIG_PATH", pattern.c_str(), 1);
    testText();
    testProperties();
    testCrc32();
    testAddresses();
    testSfv();
    testMessageLimits();
    testStorage(fs::canonical(pattern) / "roots");
    fs::remove_all(pattern);
    std::cout << checks << " checks, " << failures << " failed (CRC-32: " << crc32Implementation() << ")\n";
    return failures ? 1 : 0;
}
