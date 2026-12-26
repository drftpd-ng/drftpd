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
#include <fstream>
#include <iostream>
#include <iterator>

#include "check.h"
#include "javastream.h"
#include "messages.h"
#include "requests.h"
#include "util.h"

using namespace drftpd;

/**
 * The C++ half of the check against the Java classes, see Interop.java.
 * "write FILE" writes one of every message of the slave and of the master; "read FILE NAMES" reads what Java wrote.
 */
namespace {

int writeMessages(const char *file) {
    const std::string name = "stra\xC3\x9F" "e \xF0\x90\x90\x80.r00";
    const TransferStatus status{7, 0xCBF43926, 1500, 5000000000, true};
    std::ofstream out(file, std::ios::binary);
    out << java::STREAM_HEADER << message::slaveName(name)
        << message::handshake(true, "", "6.0.0", "abc1234", "C++ 20", "192.0.2.1,2001:db8:0:0:0:0:0:1")
        << message::handshake(false, "no such protocol", "6.0.0", "", "C++ 20", std::nullopt)
        << message::done("01");
    for (ErrorKind kind : {ErrorKind::IO, ErrorKind::FileNotFound, ErrorKind::PermissionDenied, ErrorKind::FileExists,
                           ErrorKind::TransferFailed, ErrorKind::TransferSlow, ErrorKind::TransferDenied,
                           ErrorKind::Protocol, ErrorKind::Other}) {
        out << message::error("02", SlaveError(kind, "problem with " + name));
    }
    out << message::maxPath("03", 4096) << message::checksum("04", 0xFFFFFFFF) << message::sslCheck("05", true)
        << message::siteBot("hello") << message::diskStatus({123, 456789012345})
        << message::transferStarted("06", 54321, status) << message::transferStatus(status)
        << message::transferError(status, SlaveError(ErrorKind::TransferSlow, "too slow"))
        << message::remerge("/dir/" + name, {{"a", false, 1700000000000, 5000000000}, {name, true, 1, 0}}, 1600000000000)
        << message::remerge("/empty", {}, 5);
    SystemInfo info;
    info.osName = "Linux";
    info.osVersion = "6";
    info.osArch = "amd64";
    info.runtime = "C++";
    info.version = "6.0.0";
    info.processors = 4;
    info.loadAverage = 0.5;
    info.totalMemory = 16;
    info.uptime = 99;
    info.roots = {{"/site", 1, 2, "8:1"}, {"/site2", 3, 4, "8:2"}};
    out << message::systemInfo("07", info);
    SfvInfo sfv;
    sfv.fileName = "x.sfv";
    sfv.checksum = 5;
    for (int i = 0; i < 20; ++i) {
        sfv.entries["file.R" + std::to_string(i)] = 0xFFFFFFFF - i;
    }
    out << message::sfv("08", sfv) << message::zipCrc("09", true) << message::diz("0a", {true, 12, "ZGl6"});
    Mp3Info mp3;
    mp3.bitrate = 128000;
    mp3.runtime = 1234.5f;
    mp3.encoding = "CBR";
    mp3.sampleRate = "44.1 kHz";
    mp3.stereoMode = "Stereo";
    out << message::mp3("0b", std::nullopt) << message::mp3("0c", mp3);
    mp3.tag = Id3Tag{-2, 7, "artist", "album", "title", "comment", "2024"};
    out << message::mp3("0d", mp3)
        << message::flac("0e", {2, 48000, 2.5f, 3, "album", "artist", "genre", "title", "2024"})
        << message::imdb("0f", "x.nfo", 0xFFFFFFFF, "https://imdb.com/title/tt1")
        << message::imdb("10", "y.nfo", 1, std::nullopt);
    MediaInfo media;
    out << message::mediaInfo("11", std::nullopt) << message::mediaInfo("12", media);
    media.sampleOk = false;
    media.fileSize = 5000000000;
    media.calculatedSize = 6;
    media.realFormat = "MP4";
    media.uploadedFormat = "MKV";
    media.general = MediaInfo::Section{{"Format", "MPEG-4"}, {"File size", "5 B"}};
    for (int i = 0; i < 40; ++i) {
        (*media.general)["key " + std::to_string(i)] = "value";
    }
    media.video = {{{"Format", "AVC"}}};
    media.audio = {{{"Format", "AAC"}}, {{"Format", "AC-3"}}};
    media.subtitles = {{}};
    out << message::mediaInfo("13", media)
        << message::rarHeaders("14", {RarHeaders::Ok, name, 5000000000, std::string("Rar!\0\xFF", 6), true})
        << message::rarHeaders("15", {RarHeaders::Rar5, "OK", 1, "", false})
        << message::rarHeaders("16", {RarHeaders::NotRar, "x", 0, "", false})
        << message::storedFile("17", std::string("\0\x01", 2)) << message::storedFile("18", "")
        << message::sample("19", {SampleResult::Ok, "", "srs"})
        << message::sample("1a", {SampleResult::NoData, "too small", ""})
        << message::sample("1b", {SampleResult::Busy, "BUSY", ""})
        << message::speedTest("1c", {93.5f, 250.25f, 12, "http://192.0.2.1/upload.php"})
        << message::speedTest("1d", {0, 0, 2147483647, std::nullopt})
        << message::speedTestServers("1e", "[{\"name\":\"Z\xC3\xBCrich\"}]")
        << message::speedTestServers("1f", std::nullopt)
        << request::protocols({"BasicProtocol", "ZipscriptProtocol"}) << request::command("20", "ping", {})
        << request::command("21", "rename", {"/a", "/" + name, ""});
    return out.flush() ? 0 : 1;
}

int readMessages(const char *file, const char *names) {
    std::ifstream in(file, std::ios::binary);
    java::Reader reader(java::FROM_MASTER, [&](char *to, size_t n) {
        if (!in.read(to, std::streamsize(n))) {
            throw java::ProtocolError("end of the file");
        }
    });
    reader.header();
    const std::vector<std::string> protocols = asStringList(reader.message());
    CHECK_EQUAL(protocols.size(), size_t(2));
    CHECK_EQUAL(protocols.at(1), std::string("ZipscriptProtocol"));
    std::optional<Command> none = asCommand(reader.message());
    CHECK(!none);
    std::optional<Command> plain = asCommand(reader.message());
    CHECK(plain && plain->name == "ping" && plain->index == "00" && plain->args.size() == 1 && plain->arg(0).empty());
    std::optional<Command> one = asCommand(reader.message());
    CHECK(one && one->args.size() == 1 && one->arg(0) == "/a \xF0\x90\x90\x80 \xC3\xA9");
    for (int i = 0; i < 1000; ++i) { // the references of one message must not reach the next one
        std::optional<Command> many = asCommand(reader.message());
        CHECK(many && many->name == "receive" && many->args.size() == 3 && many->arg(0) == std::to_string(i)
              && many->arg(1).size() == 70000 && many->arg(2) == many->name);
    }

    // the names are sorted with String.CASE_INSENSITIVE_ORDER
    std::ifstream list(names);
    std::string previous, line;
    std::getline(list, previous);
    int count = 1;
    while (std::getline(list, line)) {
        const int sign = line[0] == '=' ? 0 : -1;
        line.erase(0, 1);
        if (count == 1) {
            previous.erase(0, 1);
        }
        const int order = compareIgnoreCase(previous, line);
        CHECK_EQUAL(order < 0 ? -1 : order > 0 ? 1 : 0, sign);
        previous = line;
        ++count;
    }
    CHECK(count > 60000);
    std::cout << checks << " checks, " << failures << " failed\n";
    return failures ? 1 : 0;
}

} // namespace

int main(int argc, char **argv) {
    const std::string mode = argc > 1 ? argv[1] : "";
    if (mode == "write" && argc == 3) {
        return writeMessages(argv[2]);
    }
    if (mode == "read" && argc == 4) {
        return readMessages(argv[2], argv[3]);
    }
    std::cerr << "usage: interop write FILE | read FILE NAMES\n";
    return 2;
}
