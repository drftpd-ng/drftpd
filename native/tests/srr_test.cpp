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

#include <chrono>
#include <filesystem>
#include <fstream>
#include <random>
#include <thread>

#include "messages.h"
#include "srr.h"

using namespace drftpd;
namespace fs = std::filesystem;

namespace {

std::string number(uint64_t v, int bytes, bool bigEndian) {
    std::string s;
    for (int i = 0; i < bytes; ++i) {
        s += char(v >> (8 * (bigEndian ? bytes - 1 - i : i)));
    }
    return s;
}

std::string le(uint64_t v, int bytes) {
    return number(v, bytes, false);
}

std::string be(uint64_t v, int bytes = 4) {
    return number(v, bytes, true);
}

/** The two blocks that every SRS file has. */
std::string fileData(const std::string &name, size_t size, uint32_t crc) {
    return le(3, 2) + le(6, 2) + "DrFTPD" + le(name.size(), 2) + name + le(size, 8) + le(crc, 4);
}

std::string trackData(uint32_t number, size_t size, const std::string &signature) {
    const bool big = number > 0xffff;
    return le(big ? 8 : 0, 2) + le(number, big ? 4 : 2) + le(size, 4) + le(0, 8) + le(signature.size(), 2) + signature;
}

class Files {
public:
    explicit Files(fs::path dir) : _dir(std::move(dir)) { fs::create_directories(_dir); }

    std::string write(const std::string &name, const std::string &data) const {
        std::ofstream(_dir / name, std::ios::binary) << data;
        return (_dir / name).string();
    }

    SampleResult sample(const std::string &data) const { return readSample(write("sample", data), 1 << 30); }

    std::string rarProblem(const std::string &data) const {
        try {
            readRarHeaders(write("x.rar", data));
        } catch (const SlaveError &e) {
            return e.what();
        }
        return "";
    }

private:
    fs::path _dir;
};

// ---- RAR ----

const std::string RAR("Rar!\x1a\x07\x00", 7);

std::string block(int type, int flags, const std::string &rest) {
    return "cc" + le(uint64_t(type), 1) + le(uint64_t(flags), 2) + le(7 + rest.size(), 2) + rest;
}

std::string fileBlock(int type, const std::string &name, uint64_t packed, bool large = false) {
    return block(type, large ? 0x8100 : 0x8000, le(packed, 4) + std::string(15, 'f') + le(name.size(), 2) + "attr"
            + (large ? le(packed >> 32, 4) + "high" : "") + name);
}

void testRar(const Files &files) {
    const std::string main = block(0x73, 0, "mainxx"), end = block(0x7b, 0, "");
    const std::string file = fileBlock(0x74, "a.mkv", 1000), large = fileBlock(0x74, "b.mkv", 10, true);
    const std::string comment = fileBlock(0x7a, "CMT", 5), recovery = fileBlock(0x7a, "RR", 700);
    const std::string path = files.write("r.rar", RAR + main + file + std::string(1000, 'p') + large
            + std::string(10, 'p') + comment + "hello" + recovery + std::string(700, 'r') + end + "tail");
    const RarHeaders headers = readRarHeaders(path);
    CHECK(headers.status == RarHeaders::Ok);
    CHECK_EQUAL(headers.name, std::string("r.rar"));
    CHECK_EQUAL(headers.size, int64_t(fs::file_size(path)));
    CHECK(headers.recoveryRemoved);
    CHECK(headers.blocks == RAR + main + file + large + comment + "hello" + recovery + end + "lll" + le(0x8000, 2)
            + le(11, 2) + le(4, 4) + "tail");
    CHECK(!readRarHeaders(files.write("s.rar", RAR + main)).recoveryRemoved);

    CHECK(readRarHeaders(files.write("s.rar", std::string("Rar!\x1a\x07\x01\x00", 8) + "x")).status == RarHeaders::Rar5);
    CHECK(readRarHeaders(files.write("s.rar", "Rar!")).status == RarHeaders::NotRar);
    CHECK(readRarHeaders(files.write("s.rar", "")).status == RarHeaders::NotRar);

    CHECK_EQUAL(files.rarProblem(RAR + file + "p"), std::string("x.rar: block data at offset 7 runs past the end of the "
            "file"));
    CHECK_EQUAL(files.rarProblem(RAR + fileBlock(0x74, "x", ~0ULL, true)), std::string("x.rar: block data at offset 7 "
            "runs past the end of the file"));
    CHECK_EQUAL(files.rarProblem(RAR + main.substr(0, 5)), std::string("x.rar: truncated block header at offset 7"));
    CHECK_EQUAL(files.rarProblem(RAR + main.substr(0, 9)), std::string("x.rar: truncated block at offset 7"));
    CHECK_EQUAL(files.rarProblem(RAR + block(0x7c, 0, "")), std::string("x.rar: unknown block type 0x7c at offset 7"));
    CHECK_EQUAL(files.rarProblem(RAR + RAR), std::string("x.rar: marker block at offset 7"));
    CHECK_EQUAL(files.rarProblem(RAR + block(0x73, 0x80, "mainxx")),
            std::string("x.rar: encrypted headers are not supported"));
    CHECK_EQUAL(files.rarProblem(RAR + end + std::string(65537, 'x')),
            std::string("x.rar: 65537 bytes after the end of archive block"));
    const std::string big = fileBlock(0x7a, "CMT", 1 << 20) + std::string(1 << 20, 'c');
    CHECK_EQUAL(files.rarProblem(RAR + big), std::string("x.rar: SRR data for this volume above 1048576 bytes"));
}

// ---- samples ----

std::string bytes(int seed, size_t length) {
    std::mt19937 random{unsigned(seed)};
    std::string s;
    for (size_t i = 0; i < length; ++i) {
        s += char(random());
    }
    return s;
}

uint32_t crcOf(const std::string &srs, const std::string &name) { // as the SRS file has it
    const size_t at = srs.find("DrFTPD") + 6 + 2 + name.size() + 8;
    uint32_t crc = 0;
    for (int i = 3; i >= 0; --i) {
        crc = crc << 8 | uint8_t(srs.at(at + size_t(i)));
    }
    return crc;
}

std::string element(const std::string &id, const std::string &content) {
    return id + (content.size() < 127 ? be(0x80 | content.size(), 1) : be(0x4000 | content.size(), 2)) + content;
}

std::string mkvBlock(int track, int flags, const std::string &data) {
    return element("\xA3", be(uint64_t(0x80 | track), 1) + std::string("\0\1", 2) + be(uint64_t(flags), 1) + data);
}

/** The structure of a Matroska file with the given blocks, or with what is left of them. */
std::string mkv(const std::string &blocks, const std::string &attached, const std::string &srs = "") {
    const std::string ebml = element("\x1A\x45\xDF\xA3", "webm"), segment = "\x18\x53\x80\x67\x01" + std::string(7, '\xFF');
    return ebml + segment + srs + element("\x16\x54\xAE\x6B", element("\xAE", element("\xD7", "\2"))) + attached
            + blocks;
}

std::string without(const std::string &element, size_t data) {
    return element.substr(0, element.size() - data);
}

void testMkv(const Files &files) {
    const std::string a = bytes(1, 100), b = bytes(2, 300), c = bytes(3, 90);
    const std::string first = mkvBlock(1, 0, a), second = mkvBlock(1, 0, b);
    const std::string xiph = mkvBlock(2, 2, std::string("\2\xFF\1\5", 4) + b), fixed = mkvBlock(2, 4, "\1" + a);
    const std::string ebml = mkvBlock(2, 6, "\2\x9E\xBF" + c); // two sizes, the third is the rest
    const std::string font = element("\x46\x5C", a), list = "\x19\x41\xA4\x69";
    const std::string sample = mkv(first + second + xiph + fixed + ebml, element(list, element("\x61\xA7", font)));
    const SampleResult result = files.sample(sample);
    CHECK_EQUAL(result.reason, std::string());
    const std::string fileBlock = element("ju", fileData("sample", sample.size(), crcOf(result.srs, "sample")));
    const std::string tracks = element("ku", trackData(2, 300 + 100 + 90, b.substr(0, 256)))
            + element("ku", trackData(1, 400, a + b.substr(0, 156)));
    std::string attached = element(list, element("\x61\xA7", font));
    attached = without(attached, a.size());
    CHECK(result.srs == mkv(without(first, 100) + without(second, 300) + without(xiph, 300) + without(fixed, 100)
            + without(ebml, 90), attached, element("\x1Fiuv", fileBlock + tracks)));

    // text at the start makes the signature longer, subtitles have nothing else
    const std::string options = std::string(700, 't') + a;
    CHECK(files.sample(mkv(mkvBlock(2, 0, options), "")).srs.find(trackData(2, 800, options.substr(0, 768)))
            != std::string::npos);
    const std::string subtitle(12000, 's');
    CHECK(files.sample(mkv(mkvBlock(2, 0, subtitle), "")).srs.find(trackData(2, 12000, subtitle.substr(0, 256)))
            != std::string::npos);

    CHECK_EQUAL(files.sample(sample.substr(0, sample.size() - 1)).reason.substr(0, 9), std::string("truncated"));
    CHECK_EQUAL(files.sample(mkv(mkvBlock(1, 6, std::string(1, '\0')), "")).reason.substr(0, 11),
            std::string("unsupported"));
    CHECK_EQUAL(files.sample(mkv("", "")).reason, std::string("no track data"));
    CHECK_EQUAL(files.sample(element("\x1A\x45\xDF\xA3", "webm and more")).reason, std::string("no media data"));
}

std::string chunk(const std::string &id, const std::string &content) {
    return id + le(content.size(), 4) + content + (content.size() & 1 ? std::string(1, '\x7F') : "");
}

void testAvi(const Files &files) {
    const std::string video = bytes(4, 400), audio = bytes(5, 33);
    const std::string head = chunk("LIST", "hdrl" + chunk("avih", std::string(56, 'h')));
    const std::string movi = "movi" + chunk("00dc", video) + chunk("01wb", audio) + chunk("00dc", "end!");
    const std::string sample = chunk("RIFF", "AVI " + head + chunk("LIST", movi) + chunk("idx1", "index"));
    const SampleResult result = files.sample(sample);
    CHECK_EQUAL(result.reason, std::string());
    std::string blocks = chunk("SRSF", fileData("sample", sample.size(), crcOf(result.srs, "sample")))
            + chunk("SRST", trackData(0, 404, video.substr(0, 256))) + chunk("SRST", trackData(1, 33, audio));
    if (audio.size() % 2) { // the padding of the last block is 0
        blocks.back() = '\0';
    }
    CHECK(result.srs == "RIFF" + le(sample.size() - 8, 4) + "AVI " + head + "LIST" + le(movi.size(), 4) + "movi"
            + blocks + "00dc" + le(400, 4) + "01wb" + le(33, 4) + "\x7F" + "00dc" + le(4, 4) + chunk("idx1", "index"));

    CHECK_EQUAL(files.sample(chunk("RIFF", "WAVEfmt or so")).reason,
            std::string("unsupported: RIFF file that is not an AVI"));
    CHECK_EQUAL(files.sample(sample.substr(0, 60)).status, SampleResult::NoData);
    const std::string twice = chunk("RIFF", "AVI " + chunk("LIST", movi) + chunk("LIST", movi));
    CHECK_EQUAL(files.sample(twice).reason, std::string("unsupported: more than one movi list"));
}

std::string box(const std::string &type, const std::string &content) {
    return be(8 + content.size()) + type + content;
}

std::string mp4Track(uint32_t id, const std::string &sizes, const std::string &chunks, const std::string &offsets) {
    return box("trak", box("tkhd", be(0) + be(0) + be(0) + be(id) + "rest")
            + box("mdia", box("minf", box("stbl", box("stsc", chunks) + box("stsz", sizes) + offsets))));
}

void testMp4(const Files &files) {
    // video in 2 chunks (2 samples and 1), a track with 4 samples of 50 bytes in one chunk between them
    const std::string video = bytes(6, 100 + 120 + 200), audio = bytes(7, 200);
    const std::string media = video.substr(0, 220) + audio + video.substr(220);
    const std::string ftyp = box("ftyp", "isom");
    const size_t start = ftyp.size() + 8;
    auto moov = [&](uint32_t last) {
        return box("moov", mp4Track(1, be(0) + be(0) + be(3) + be(100) + be(120) + be(last),
                be(0) + be(2) + be(1) + be(2) + be(1) + be(2) + be(1) + be(1),
                box("stco", be(0) + be(2) + be(start) + be(start + 420)))
                + mp4Track(70000, be(0) + be(50) + be(4), be(0) + be(1) + be(1) + be(4) + be(1),
                box("co64", be(0) + be(1) + be(start + 220, 8))));
    };
    const std::string sample = ftyp + box("mdat", media) + moov(200);
    const SampleResult result = files.sample(sample);
    CHECK_EQUAL(result.reason, std::string());
    CHECK(result.srs == ftyp + box("SRSF", fileData("sample", sample.size(), crcOf(result.srs, "sample")))
            + box("SRST", trackData(1, 420, video.substr(0, 256))) + box("SRST", trackData(70000, 200, audio))
            + be(8 + media.size()) + "mdat" + moov(200));

    CHECK_EQUAL(files.sample(ftyp + box("mdat", media) + moov(201)).reason,
            std::string("the tracks have 621 bytes, the mdat box 620"));
    CHECK_EQUAL(files.sample(ftyp + box("mdat", media) + moov(0xFFFFFFFF)).reason,
            std::string("track 1 is larger than the file"));
    CHECK_EQUAL(files.sample(ftyp + box("moof", "")).reason, std::string("unsupported: fragmented MP4"));

    // damaged samples end in an answer, whatever is wrong with them (the sanitizers watch)
    std::mt19937 random(1);
    for (const std::string &good : {sample, files.sample(sample).srs}) {
        for (int i = 0; i < 2000; ++i) {
            std::string bad = good;
            for (int n = 0; n < 2; ++n) {
                bad[random() % bad.size()] = "\0\1\xFF\x7F"[random() % 4];
            }
            ++checks;
            files.sample(bad);
        }
    }
}

void testSamples(const Files &files) {
    CHECK_EQUAL(files.sample("too small").reason, std::string("too small, 9 bytes"));
    CHECK_EQUAL(files.sample(std::string(20, 'x')).reason, std::string("unsupported: not a MKV, MP4 or AVI file"));
    const std::string large = chunk("RIFF", "AVI " + chunk("LIST", "movi" + chunk("00dc", std::string(3 << 20, 'v'))));
    const std::string path = files.write("large", large);
    CHECK_EQUAL(readSample(path, 1000).reason, "too large, " + std::to_string(large.size()) + " bytes");
    CHECK_THROWS(readSample(path + ".none", 1000), SlaveError);
    CHECK_EQUAL(readSample(path, 1 << 30, {1 << 30, 0}).reason.substr(0, 21), std::string("reading took too long"));

    // 3 MB at 6 MB/s: a second sample meanwhile, and one that is moved away
    SampleResult slow;
    std::thread reader([&] { slow = readSample(path, 1 << 30, {6 << 20, 45}); });
    std::this_thread::sleep_for(std::chrono::milliseconds(100));
    CHECK_EQUAL(files.sample(large).status, SampleResult::Busy);
    reader.join();
    CHECK_EQUAL(slow.status, SampleResult::Ok);
    std::thread moved([&] { slow = readSample(path, 1 << 30, {6 << 20, 45}); });
    std::this_thread::sleep_for(std::chrono::milliseconds(100));
    fs::rename(path, path + ".moved");
    moved.join();
    CHECK_EQUAL(slow.status, SampleResult::Busy);
    CHECK_EQUAL(slow.reason, std::string("the sample was moved or changed while it was read"));
}

} // namespace

void testSrr(const fs::path &dir) {
    const Files files(dir);
    testRar(files);
    testMkv(files);
    testAvi(files);
    testMp4(files);
    testSamples(files);
}
