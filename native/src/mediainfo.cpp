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
#include "media.h"

#include "net.h"
#include "util.h"

#include <cstring>
#include <filesystem>
#include <stdexcept>

#include <fcntl.h>
#include <spawn.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

namespace drftpd {

namespace {

constexpr size_t MAX_OUTPUT = 16 << 20;

/** Runs mediainfo with one argument and returns what it prints; nothing when it cannot be run or fails. */
std::optional<std::string> runMediaInfo(const std::string &argument) {
    int ends[2];
    if (pipe(ends) != 0) {
        throw std::runtime_error("pipe: " + errnoText(errno));
    }
    Fd in(ends[0]), out(ends[1]);
    fcntl(in.get(), F_SETFD, FD_CLOEXEC);
    fcntl(out.get(), F_SETFD, FD_CLOEXEC);

    posix_spawn_file_actions_t actions;
    posix_spawn_file_actions_init(&actions);
    posix_spawn_file_actions_addopen(&actions, 0, "/dev/null", O_RDONLY, 0);
    posix_spawn_file_actions_adddup2(&actions, out.get(), 1);
    posix_spawn_file_actions_addopen(&actions, 2, "/dev/null", O_WRONLY, 0);
    std::string program = "mediainfo", text = argument;
    char *arguments[] = {program.data(), text.data(), nullptr};
    pid_t pid = 0;
    const int error = posix_spawnp(&pid, program.c_str(), &actions, nullptr, arguments, environ);
    posix_spawn_file_actions_destroy(&actions);
    if (error != 0) {
        logWarn("mediainfo cannot be started: " + errnoText(error));
        return std::nullopt;
    }
    out.reset();

    std::string output;
    char buffer[16384];
    while (true) {
        const ssize_t n = read(in.get(), buffer, sizeof buffer);
        if (n > 0 && output.size() <= MAX_OUTPUT) {
            output.append(buffer, size_t(n));
        } else if (n == 0 || (n < 0 && errno != EINTR)) {
            break;
        } else if (n > 0) {
            break; // far too much: closing the pipe ends mediainfo
        }
    }
    in.reset();
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) {
            return std::nullopt;
        }
    }
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        return std::nullopt;
    }
    return output;
}

/** "General", "Video #2" and so on; the name of the section in lower case, empty for any other line. */
std::string sectionName(std::string_view line) {
    for (std::string_view name : {"general", "video", "audio", "text", "chapters", "conformance errors"}) {
        if (line.size() >= name.size() && equalsIgnoreCase(line.substr(0, name.size()), name)) {
            std::string_view rest = line.substr(name.size());
            if (rest.empty() || (rest.size() > 2 && rest.substr(0, 2) == " #"
                                 && rest.find_first_not_of("0123456789", 2) == std::string_view::npos)) {
                return std::string(name);
            }
        }
    }
    return "";
}

const std::string *valueOf(const MediaInfo::Section &section, const char *key) {
    auto found = section.find(key);
    return found == section.end() ? nullptr : &found->second;
}

/** "12.3 MiB (95%)" in bytes, 0 without a unit. */
int64_t streamSize(const std::string &text) {
    std::vector<std::string> words = split(text, ' ');
    return words.size() < 2 ? 0 : parseBytes(words[0] + words[1]);
}

std::string upperCase(std::string s) {
    for (char &c : s) {
        c = char(c >= 'a' && c <= 'z' ? c - 32 : c);
    }
    return s;
}

/**
 * The size that the boxes of an MP4 add up to. Nothing when the boxes cannot be followed: then the result is unknown,
 * and the file is not called bad.
 */
std::optional<int64_t> mp4Size(const std::string &file, int64_t size) {
    Fd in(open(file.c_str(), O_RDONLY | O_CLOEXEC));
    int64_t position = 0;
    while (in && position < size) {
        uint8_t b[16];
        const ssize_t n = pread(in.get(), b, sizeof b, off_t(position));
        if (n < 0) {
            return std::nullopt;
        }
        if (n < 8) {
            return position; // no room for a box: something was added to the file
        }
        uint64_t length = uint64_t(b[0]) << 24 | uint64_t(b[1]) << 16 | uint64_t(b[2]) << 8 | b[3];
        if (length == 0) {
            return size; // the box goes on to the end of the file
        }
        if (length == 1) {
            if (n < 16) {
                return std::nullopt;
            }
            length = 0;
            for (int i = 8; i < 16; ++i) {
                length = length << 8 | b[i];
            }
        }
        if (length < 8 || length > uint64_t(INT64_MAX - position)) {
            return std::nullopt;
        }
        if (position + int64_t(length) > size) {
            return std::nullopt; // cut off. The Java slave accepts it too, and the master deletes what is called bad
        }
        position += int64_t(length);
    }
    return in ? std::optional(position) : std::nullopt;
}

} // namespace

bool hasMediaInfo() {
    return runMediaInfo("--version").has_value();
}

MediaInfo parseMediaInfo(std::string_view output) {
    MediaInfo info;
    MediaInfo::Section values;
    std::string section;
    std::string header; // the line that started the section
    auto finish = [&] {
        if (section == "video") {
            info.video.push_back(std::move(values));
        } else if (section == "audio") {
            info.audio.push_back(std::move(values));
        } else if (section == "text") {
            info.subtitles.push_back(std::move(values));
        } else if (section == "general") {
            info.general = std::move(values);
        }
        values.clear();
    };
    for (std::string &line : split(output, '\n')) {
        if (!line.empty() && line.back() == '\r') {
            line.pop_back();
        }
        std::string name = sectionName(line);
        if (!name.empty()) {
            if (!equalsIgnoreCase(line, header)) {
                finish();
                section = name;
                header = line;
            }
            continue;
        }
        // "Key      : value"
        auto space = [](char c) { return c == ' ' || (c >= '\t' && c <= '\r'); };
        size_t colon = line.find(": ");
        while (colon != std::string::npos && (colon == 0 || !space(line[colon - 1]))) {
            colon = line.find(": ", colon + 1);
        }
        if (colon == std::string::npos) {
            continue;
        }
        size_t end = colon;
        while (end > 0 && space(line[end - 1])) {
            --end;
        }
        std::string key = line.substr(0, end), value = line.substr(colon + 2);
        if (section == "general" && key == "General compliance") {
            info.compliance.push_back(value);
        }
        values[key] = std::move(value);
    }
    finish();
    return info;
}

void checkSample(MediaInfo &info, const std::string &file) {
    const std::string *format = info.general ? valueOf(*info.general, "Format") : nullptr;
    const std::string name = file.substr(file.rfind('/') + 1);
    const size_t dot = name.rfind('.');
    const std::string extension = dot == std::string::npos ? "" : upperCase(name.substr(dot + 1));
    const std::string real = !format ? extension : *format == "MPEG-4" ? "MP4" : *format == "Matroska" ? "MKV" : *format;

    if (real == "MP4") {
        std::optional<int64_t> size = mp4Size(file, info.fileSize);
        if (!size) {
            logWarn("MP4: the boxes of " + file + " do not fit in the file, or are damaged: its size is not checked");
        } else if (*size != info.fileSize) {
            info.sampleOk = false;
            info.calculatedSize = *size;
        }
    } else if (real == "MKV") {
        bool incomplete = false;
        for (const std::string &line : info.compliance) {
            if (line.find("File size") != std::string::npos
                    && line.find("less than expected size") != std::string::npos) {
                incomplete = true;
                static constexpr std::string_view EXPECTED = "expected size at least ";
                const size_t at = line.find(EXPECTED);
                if (at != std::string::npos) {
                    const size_t start = at + EXPECTED.size();
                    try {
                        info.calculatedSize = parseLong(
                                line.substr(start, line.find_first_not_of("0123456789", start) - start));
                    } catch (const std::invalid_argument &) {
                        logWarn("MKV: no size in: " + line);
                    }
                }
            }
        }
        const std::string *errors = info.general ? valueOf(*info.general, "Conformance errors") : nullptr;
        if (incomplete || (errors && *errors != "0")) {
            info.sampleOk = false;
            // as the Java slave does: the master takes the file out of its list
            if (unlink(file.c_str()) == 0) {
                logWarn("MKV: deleted the incomplete file " + file);
            } else {
                logError("MKV: the incomplete file " + file + " could not be deleted: " + errnoText(errno));
            }
        }
    } else if (real == "AVI") {
        const std::string *size = info.general ? valueOf(*info.general, "File size") : nullptr;
        const std::string *video = info.video.empty() ? nullptr : valueOf(info.video[0], "Stream size");
        const std::string *audio = info.audio.empty() ? nullptr : valueOf(info.audio[0], "Stream size");
        if (size && video && audio) {
            try {
                const int64_t streams = streamSize(*video) + streamSize(*audio);
                if (streams > streamSize(*size)) {
                    info.sampleOk = false;
                    info.calculatedSize = streams;
                }
            } catch (const std::invalid_argument &e) {
                logWarn("AVI: the sizes of " + file + " cannot be read: " + e.what());
            }
        } else {
            info.sampleOk = false;
        }
    }

    if ((extension == "MP4" || extension == "MKV" || extension == "AVI") && real != extension) {
        info.realFormat = real;
        info.uploadedFormat = extension;
        info.sampleOk = false;
    }
}

std::optional<MediaInfo> readMediaInfo(const std::string &file) {
    // the output holds the path, and a name can't be taken for an option when the path is absolute
    const std::string path = std::filesystem::absolute(file).lexically_normal().string();
    struct stat s{};
    if (stat(path.c_str(), &s) != 0) {
        throw std::runtime_error("Unable to read " + path + ": " + errnoText(errno));
    }
    std::optional<std::string> output = runMediaInfo(path);
    if (!output) {
        logError("mediainfo failed for " + path);
        return std::nullopt;
    }
    MediaInfo info = parseMediaInfo(*output);
    info.fileSize = s.st_size;
    checkSample(info, path);
    return info;
}

} // namespace drftpd
