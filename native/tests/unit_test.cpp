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
#include "media.h"
#include "messages.h"
#include "net.h"
#include "storage.h"
#include "util.h"
#include "zipscript.h"

using namespace drftpd;
namespace fs = std::filesystem;

void testSrr(const fs::path &dir); // srr_test.cpp
void testHttp();                   // http_test.cpp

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

void testAudio(const fs::path &base) {
    // MPEG-1 layer III, 128 kbit/s, 44.1 kHz, joint stereo: frames of 417 bytes
    const std::string frame = std::string("\xFF\xFB\x90\x40", 4) + std::string(413, '\0');
    std::string tag = "TAG" + std::string("Title").append(25, ' ') + std::string("Bj\xF6rk").append(25, '\0')
            + std::string(30, '\0') + "2024" + std::string(29, '\0') + "\x07\x11";
    std::string file = (base / "a.mp3").string();
    writeFile(file, "ID3" + std::string("\4\0\0\0\0\0\3", 7) + "abc" + frame + frame + frame + tag);
    std::optional<Mp3Info> mp3 = readMp3(file);
    CHECK(mp3 && mp3->bitrate == 128000 && mp3->sampleRate == "44.1 kHz" && mp3->encoding == "CBR"
          && mp3->stereoMode == "Joint stereo" && mp3->runtime > 78 && mp3->runtime < 79);
    CHECK(mp3 && mp3->tag && mp3->tag->title == "Title" && mp3->tag->artist == "Bj\xC3\xB6rk" && mp3->tag->year == "2024"
          && mp3->tag->track == 7 && mp3->tag->genre == 17);
    std::string variable = frame;
    variable.replace(36, 16, std::string("Xing\0\0\0\3\0\0\0\x64\0\0\xA0\0", 16)); // 100 frames, 40960 bytes
    writeFile(file, variable + frame);
    mp3 = readMp3(file);
    CHECK(mp3 && mp3->encoding == "VBR" && mp3->bitrate == 125000 && int(mp3->runtime) == 2612 && !mp3->tag);
    writeFile(file, std::string(100000, 'x'));
    CHECK(!readMp3(file));
    writeFile(file, "");
    CHECK(!readMp3(file));

    auto block = [](char type, const std::string &data) {
        return std::string{type, char(data.size() >> 16), char(data.size() >> 8), char(data.size())} + data;
    };
    auto entry = [](const std::string &text) {
        return std::string{char(text.size()), char(text.size() >> 8), char(text.size() >> 16), '\0'} + text;
    };
    // 48 kHz, 2 channels, 96000 samples
    const std::string info = std::string(10, '\0') + std::string("\x0B\xB8\x02\xF0\0\1\x77\0", 8) + std::string(16, '\0');
    const std::string comments = entry("encoder") + std::string("\4\0\0\0", 4) + entry("ARTIST=A=B") + entry("title=T")
            + entry("Track=3/12") + entry("artist=second");
    file = (base / "a.flac").string();
    writeFile(file, "fLaC" + block(0, info) + block(1, "padding") + block(char(0x84), comments));
    FlacInfo flac = readFlac(file);
    CHECK_EQUAL(flac.sampleRate, 48000);
    CHECK_EQUAL(flac.channels, 2);
    CHECK_EQUAL(flac.runtime, 2.0f);
    CHECK_EQUAL(flac.artist, std::string("A=B"));
    CHECK_EQUAL(flac.title, std::string("T"));
    CHECK_EQUAL(flac.track, 3);
    writeFile(file, "fLaC" + block(0, info) + block(char(0x84), comments.substr(0, 30)));
    CHECK_THROWS(readFlac(file), std::runtime_error);
    writeFile(file, "fLaC" + block(0, info));
    CHECK_THROWS(readFlac(file), std::runtime_error);
    writeFile(file, "RIFF");
    CHECK_THROWS(readFlac(file), std::runtime_error);

    // damaged files are read or refused, never a crash
    std::mt19937 random(3);
    const std::string goodFlac = "fLaC" + block(0, info) + block(char(0x84), comments);
    for (int i = 0; i < 2000; ++i) {
        std::string bad = i % 2 ? goodFlac : variable + frame + tag;
        for (int n = 1 + int(random() % 4); n > 0; --n) {
            bad[random() % (i % 2 ? bad.size() : 60)] = char(random());
        }
        writeFile(file, bad);
        ++checks;
        try {
            readMp3(file);
            readFlac(file);
        } catch (const std::runtime_error &) {
        }
    }
}

void testVideo(const fs::path &base) {
    CHECK_EQUAL(findImdbUrl("x\r\nHTTP://www.IMDB.com/Title/TT0123/ y").value_or(""),
                std::string("https://imdb.com/title/tt0123"));
    CHECK_EQUAL(findImdbUrl("/title/tt1 /title/tt2\n/title/tt3").value_or(""), std::string("https://imdb.com/title/tt2"));
    CHECK(!findImdbUrl("imdb.com/title/ttx"));
    CHECK(!findImdbUrl(""));

    const std::string output = "General\nFormat    : MPEG-4\nFile size : 1.00 KiB\n\nVideo\nWidth : 16: 9\n\n"
                               "Audio #1\nFormat : AAC\n\nAudio #2\nFormat : AC-3\n\nText\nFormat : UTF-8\n\nMenu\n0 : x\n";
    MediaInfo info = parseMediaInfo(output);
    CHECK(info.general && info.general->at("Format") == "MPEG-4" && info.general->at("File size") == "1.00 KiB");
    CHECK_EQUAL(info.video.size(), size_t(1));
    CHECK_EQUAL(info.video.at(0)["Width"], std::string("16: 9"));
    CHECK_EQUAL(info.audio.size(), size_t(2));
    CHECK_EQUAL(info.audio.at(1)["Format"], std::string("AC-3"));
    CHECK_EQUAL(info.subtitles.size(), size_t(1));

    const std::string boxes = std::string("\0\0\0\x0C" "ftypisom\0\0\0\x0A" "mdatxy", 22);
    auto check = [&](const std::string &name, const std::string &content, const std::string &printed) {
        const std::string file = (base / name).string();
        writeFile(file, content);
        MediaInfo m = parseMediaInfo(printed);
        m.fileSize = int64_t(content.size());
        checkSample(m, file);
        return m;
    };
    CHECK(check("a.mp4", boxes, output).sampleOk);
    CHECK(check("a.mp4", boxes.substr(0, 20), output).sampleOk); // see mp4Size()
    MediaInfo longer = check("a.mp4", boxes + "end", output);
    CHECK(!longer.sampleOk && longer.calculatedSize == 22);
    MediaInfo wrong = check("a.mkv", boxes, output);
    CHECK(!wrong.sampleOk && wrong.realFormat == "MP4" && wrong.uploadedFormat == "MKV");
    CHECK(fs::exists(base / "a.mkv"));
    MediaInfo cut = check("b.mkv", "x", "General\nFormat : Matroska\nGeneral compliance : File size 1 is less than expected "
                                       "size (expected size at least 5000)\n");
    CHECK(!cut.sampleOk && cut.calculatedSize == 5000);
    CHECK(!fs::exists(base / "b.mkv"));
    const std::string avi = "General\nFormat : AVI\nFile size : 3.00 MiB\n\nVideo\nStream size : 2.00 MiB (60%)\n\nAudio\n";
    CHECK(check("a.avi", "x", avi + "Stream size : 1.00 MiB (30%)\n").sampleOk);
    CHECK_EQUAL(check("a.avi", "x", avi + "Stream size : 2.00 MiB (30%)\n").calculatedSize, int64_t(4 << 20));
    CHECK(!check("a.avi", "x", avi).sampleOk);
}

void testMessageLimits() {
    // each input is a broken or a hostile stream: the reader must refuse it and not crash or allocate much
    auto read = [](std::string bytes) {
        size_t pos = 0;
        java::Reader reader(java::FROM_MASTER, [&](char *to, size_t n) {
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

    const std::string file = fs::canonical(physical).string();
    CHECK_EQUAL(storage.findRegular("/new/file"), file);
    fs::create_symlink("file", fs::path(file).parent_path() / "inside");
    fs::create_symlink(base / "outside", fs::path(file).parent_path() / "out");
    CHECK_EQUAL(storage.findRegular("/new/inside"), file);
    for (const char *path : {"/new/out", "/dir", "/none", "new/file", "/", "", "/new//file", "/new/./file", "/new/../new/file",
                             "/new\\file"}) {
        CHECK(kindOf([&] { storage.findRegular(path); }) == ErrorKind::FileNotFound);
    }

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
    testAudio(fs::path(pattern) / "audio");
    testVideo(fs::path(pattern) / "video");
    testStorage(fs::canonical(pattern) / "roots");
    testSrr(fs::path(pattern) / "srr");
    testHttp();
    fs::remove_all(pattern);
    std::cout << checks << " checks, " << failures << " failed (CRC-32: " << crc32Implementation() << ")\n";
    return failures ? 1 : 0;
}
