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
#pragma once

#include "javastream.h"
#include "media.h"
#include "speedtest.h"
#include "srr.h"

#include <cstdint>
#include <map>
#include <memory>
#include <optional>
#include <string>
#include <vector>

#include "util.h"

/** What the slave and the master say to each other, and how it looks on the wire. */
namespace drftpd {

// ---- from the master ----

struct Command {
    std::string index;
    std::string name;
    std::vector<std::string> args;

    const std::string &arg(size_t i) const; // throws SlaveError when the master sent fewer arguments
};

/** The value read from the master is a command, or nothing. */
std::optional<Command> asCommand(const java::ValuePtr &value);
/** The protocol extensions that the master asks for in the handshake; throws java::ProtocolError. */
std::vector<std::string> asStringList(const java::ValuePtr &value);

// ---- errors, which the master receives as the Java exceptions it expects ----

enum class ErrorKind {
    IO,               // java.io.IOException
    FileNotFound,     // java.io.FileNotFoundException
    PermissionDenied, // org.drftpd.common.io.PermissionDeniedException
    FileExists,       // org.drftpd.slave.exceptions.FileExistsException
    TransferFailed,   // org.drftpd.common.exceptions.TransferFailedException
    TransferSlow,     // org.drftpd.common.exceptions.TransferSlowException
    TransferDenied,   // org.drftpd.common.exceptions.TransferDeniedException
    Protocol,         // org.drftpd.common.protocol.ProtocolException
    Other             // java.lang.Exception: something is wrong with the slave, not with one request
};

class SlaveError : public std::runtime_error {
public:
    SlaveError(ErrorKind kind, const std::string &message) : std::runtime_error(message), kind(kind) {}
    ErrorKind kind;
};

// ---- to the master: each function gives one message, ready to be sent ----

struct TransferStatus {
    int32_t index = 0;
    int64_t checksum = 0;
    int64_t elapsed = 0;
    int64_t transferred = 0;
    bool finished = false;
};

struct DiskStatus {
    int64_t free = 0;
    int64_t total = 0;
};

struct RemoteInode {
    std::string name;
    bool directory = false;
    int64_t lastModified = 0;
    int64_t length = 0;
};

struct SystemInfo {
    struct Root {
        std::string path;
        int64_t free = -1;
        int64_t total = -1;
        std::string fsKey;
    };
    std::string osName, osVersion, osArch, runtime, version;
    int32_t processors = -1;
    double loadAverage = -1, cpuLoad = -1, processCpuLoad = -1;
    int64_t totalMemory = -1, freeMemory = -1, totalSwap = -1, freeSwap = -1, memoryUsed = -1, uptime = -1;
    std::vector<Root> roots;
};

struct SfvInfo {
    std::string fileName;
    int64_t checksum = 0;
    std::map<std::string, int64_t, IgnoreCaseLess> entries;
};

struct DizInfo {
    bool valid = false;
    int32_t total = 0;
    std::string text; // base64
};

namespace message {
std::string slaveName(const std::string &name);
std::string handshake(bool ok, const std::string &error, const std::string &version, const std::string &commit,
                      const std::string &runtime, const std::optional<std::string> &dataAddresses);
std::string done(const std::string &index);
std::string error(const std::string &index, const SlaveError &e);
std::string maxPath(const std::string &index, int32_t length);
std::string checksum(const std::string &index, int64_t checksum);
std::string sslCheck(const std::string &index, bool ready);
std::string siteBot(const std::string &text);
std::string diskStatus(const DiskStatus &status);
std::string transferStarted(const std::string &index, int32_t port, const TransferStatus &status);
std::string transferStatus(const TransferStatus &status);
std::string transferError(const TransferStatus &status, const SlaveError &e);
std::string remerge(const std::string &path, const std::vector<RemoteInode> &inodes, int64_t lastModified);
std::string systemInfo(const std::string &index, const SystemInfo &info);
std::string sfv(const std::string &index, const SfvInfo &sfv);
std::string zipCrc(const std::string &index, bool ok);
std::string diz(const std::string &index, const DizInfo &diz);
std::string mp3(const std::string &index, const std::optional<Mp3Info> &info);
std::string flac(const std::string &index, const FlacInfo &info);
std::string imdb(const std::string &index, const std::string &nfo, int64_t checksum,
                 const std::optional<std::string> &url);
std::string mediaInfo(const std::string &index, const std::optional<MediaInfo> &info);
std::string rarHeaders(const std::string &index, const RarHeaders &headers);
std::string storedFile(const std::string &index, const std::string &data);
std::string sample(const std::string &index, const SampleResult &result);
std::string speedTest(const std::string &index, const SpeedTestResult &result);
std::string speedTestServers(const std::string &index, const std::optional<std::string> &json);
} // namespace message

} // namespace drftpd
