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
#include "messages.h"

namespace drftpd {

using java::ClassDesc;
using java::Writer;

namespace {

// The classes of the protocol, as compiled in the 5.0 master. A class without a serialVersionUID of its own gets one
// computed by Java from its members: tests/interop checks them against the real classes.

constexpr uint8_t PLAIN = java::SERIALIZABLE;
constexpr uint8_t CUSTOM = java::SERIALIZABLE | java::WRITE_METHOD;
#define STRING "Ljava/lang/String;"

const ClassDesc Throwable{"java.lang.Throwable", -3042686055658047285LL, CUSTOM,
        {{'L', "cause", "Ljava/lang/Throwable;"}, {'L', "detailMessage", STRING},
         {'[', "stackTrace", "[Ljava/lang/StackTraceElement;"}, {'L', "suppressedExceptions", "Ljava/util/List;"}},
        nullptr};
const ClassDesc StackTrace{"[Ljava.lang.StackTraceElement;", 163864874655228473LL, PLAIN, {}, nullptr};
const ClassDesc Exception{"java.lang.Exception", -3387516993124229948LL, PLAIN, {}, &Throwable};
const ClassDesc IOException{"java.io.IOException", 7818375828146090155LL, PLAIN, {}, &Exception};
const ClassDesc FileNotFoundException{"java.io.FileNotFoundException", -897856973823710492LL, PLAIN, {}, &IOException};
const ClassDesc PermissionDeniedException{"org.drftpd.common.io.PermissionDeniedException", 6057080701412176286LL,
        PLAIN, {}, &IOException};
const ClassDesc FileExistsException{"org.drftpd.slave.exceptions.FileExistsException", 7603086353912792453LL, PLAIN,
        {}, &IOException};
const ClassDesc TransferFailedException{"org.drftpd.common.exceptions.TransferFailedException", 9028581386752885142LL,
        PLAIN, {{'L', "_status", "Lorg/drftpd/common/slave/TransferStatus;"}}, &IOException};
const ClassDesc TransferSlowException{"org.drftpd.common.exceptions.TransferSlowException", 1982949105589524797LL,
        PLAIN, {}, &TransferFailedException};
const ClassDesc TransferDeniedException{"org.drftpd.common.exceptions.TransferDeniedException", 8868380017251609445LL,
        PLAIN, {}, &Exception};
const ClassDesc ProtocolException{"org.drftpd.common.protocol.ProtocolException", -3188419452109020097LL, PLAIN, {},
        &Exception};

const ClassDesc HandshakeWrapper{"org.drftpd.common.protocol.HandshakeWrapper", 1132945343705718899LL, PLAIN,
        {{'Z', "_status", nullptr}, {'L', "_dataAddresses", STRING}, {'L', "_drftpdCommit", STRING},
         {'L', "_drftpdVersion", STRING}, {'L', "_exception", "Ljava/lang/Exception;"},
         {'L', "_javaVersion", STRING}}, nullptr};

const ClassDesc AsyncResponse{"org.drftpd.common.network.AsyncResponse", -6915699035949526136LL, PLAIN,
        {{'L', "_index", STRING}}, nullptr};
const ClassDesc AsyncResponseException{"org.drftpd.common.exceptions.AsyncResponseException", -6024340147843529987LL,
        PLAIN, {{'L', "_t", "Ljava/lang/Throwable;"}}, &AsyncResponse};
const ClassDesc AsyncResponseChecksum{"org.drftpd.slave.network.AsyncResponseChecksum", 3168184485710866449LL, PLAIN,
        {{'J', "_checksum", nullptr}}, &AsyncResponse};
const ClassDesc AsyncResponseMaxPath{"org.drftpd.slave.network.AsyncResponseMaxPath", 3801174713576198123LL, PLAIN,
        {{'I', "_maxPath", nullptr}}, &AsyncResponse};
const ClassDesc AsyncResponseSSLCheck{"org.drftpd.slave.network.AsyncResponseSSLCheck", -7870474226529820826LL, PLAIN,
        {{'Z', "_sslCheck", nullptr}}, &AsyncResponse};
const ClassDesc AsyncResponseSiteBotMessage{"org.drftpd.slave.network.AsyncResponseSiteBotMessage",
        885117010922349743LL, PLAIN, {{'L', "_message", STRING}}, &AsyncResponse};

const ClassDesc DiskStatusClass{"org.drftpd.common.slave.DiskStatus", 3573098662042584609LL, PLAIN,
        {{'J', "_free", nullptr}, {'J', "_total", nullptr}}, nullptr};
const ClassDesc AsyncResponseDiskStatus{"org.drftpd.slave.network.AsyncResponseDiskStatus", -6634069938792080068LL,
        PLAIN, {{'L', "_status", "Lorg/drftpd/common/slave/DiskStatus;"}}, &AsyncResponse};

const ClassDesc TransferIndexClass{"org.drftpd.common.slave.TransferIndex", -8537756144364407932LL, PLAIN,
        {{'I', "_index", nullptr}}, nullptr};
const ClassDesc TransferStatusClass{"org.drftpd.common.slave.TransferStatus", 8046632698191586409LL, PLAIN,
        {{'J', "_checksum", nullptr}, {'J', "_elapsed", nullptr}, {'Z', "_isFinished", nullptr},
         {'J', "_transfered", nullptr}, {'L', "_throwable", "Ljava/lang/Throwable;"},
         {'L', "_transferIndex", "Lorg/drftpd/common/slave/TransferIndex;"}}, nullptr};
const ClassDesc ConnectInfo{"org.drftpd.common.slave.ConnectInfo", -1705964477727353758LL, PLAIN,
        {{'I', "_port", nullptr}, {'L', "_transferIndex", "Lorg/drftpd/common/slave/TransferIndex;"},
         {'L', "_transferStatus", "Lorg/drftpd/common/slave/TransferStatus;"}}, nullptr};
const ClassDesc AsyncResponseTransfer{"org.drftpd.slave.network.AsyncResponseTransfer", 745439146950546485LL, PLAIN,
        {{'L', "_ci", "Lorg/drftpd/common/slave/ConnectInfo;"}}, &AsyncResponse};
const ClassDesc AsyncResponseTransferStatus{"org.drftpd.slave.network.AsyncResponseTransferStatus",
        3359551770727734939LL, PLAIN, {{'L', "_ts", "Lorg/drftpd/common/slave/TransferStatus;"}}, &AsyncResponse};

const ClassDesc ArrayList{"java.util.ArrayList", 8683452581122892189LL, CUSTOM, {{'I', "size", nullptr}}, nullptr};
const ClassDesc LightRemoteInode{"org.drftpd.common.slave.LightRemoteInode", -1924485037667897773LL, PLAIN,
        {{'Z', "_isDirectory", nullptr}, {'J', "_lastModified", nullptr}, {'J', "_length", nullptr},
         {'L', "_filename", STRING}, {'L', "_group", STRING}, {'L', "_username", STRING}}, nullptr};
const ClassDesc AsyncResponseRemerge{"org.drftpd.slave.network.AsyncResponseRemerge", 7668798252909346629LL, PLAIN,
        {{'J', "_lastModified", nullptr}, {'L', "_inodes", "Ljava/util/List;"}, {'L', "_path", STRING}},
        &AsyncResponse};

const ClassDesc SystemInfoClass{"org.drftpd.common.slave.SystemInfo", 6157924733624113021LL, PLAIN,
        {{'I', "_availableProcessors", nullptr}, {'J', "_freeMemory", nullptr}, {'J', "_freeSwap", nullptr},
         {'J', "_heapMax", nullptr}, {'J', "_heapUsed", nullptr}, {'D', "_processCpuLoad", nullptr},
         {'J', "_processUptime", nullptr}, {'D', "_systemCpuLoad", nullptr}, {'D', "_systemLoadAverage", nullptr},
         {'J', "_totalMemory", nullptr}, {'J', "_totalSwap", nullptr}, {'L', "_drftpdVersion", STRING},
         {'L', "_javaVendor", STRING}, {'L', "_javaVersion", STRING}, {'L', "_osArch", STRING},
         {'L', "_osName", STRING}, {'L', "_osVersion", STRING}, {'L', "_roots", "Ljava/util/List;"}}, nullptr};
const ClassDesc RootInfo{"org.drftpd.common.slave.SystemInfo$RootInfo", -2381541720914735146LL, PLAIN,
        {{'J', "_free", nullptr}, {'J', "_total", nullptr}, {'L', "_fsKey", STRING}, {'L', "_path", STRING}},
        nullptr};
const ClassDesc AsyncResponseSystemInfo{"org.drftpd.slave.network.AsyncResponseSystemInfo", 2342923890407073017LL,
        PLAIN, {{'L', "_systemInfo", "Lorg/drftpd/common/slave/SystemInfo;"}}, &AsyncResponse};

const ClassDesc Number{"java.lang.Number", -8742448824652078965LL, PLAIN, {}, nullptr};
const ClassDesc Long{"java.lang.Long", 4290774380558885855LL, PLAIN, {{'J', "value", nullptr}}, &Number};
const ClassDesc IgnoreCaseOrder{"java.lang.String$CaseInsensitiveComparator", 8575799808933029326LL, PLAIN, {},
        nullptr};
const ClassDesc TreeMap{"java.util.TreeMap", 919286545866124006LL, CUSTOM,
        {{'L', "comparator", "Ljava/util/Comparator;"}}, nullptr};
const ClassDesc CaseInsensitiveTreeMap{"org.drftpd.common.vfs.CaseInsensitiveTreeMap", -675555048231854267LL, PLAIN,
        {}, &TreeMap};
const ClassDesc SfvInfoClass{"org.drftpd.zipscript.common.sfv.SFVInfo", 3676427942732294804LL, PLAIN,
        {{'J', "_checksum", nullptr}, {'L', "_entries", "Lorg/drftpd/common/vfs/CaseInsensitiveTreeMap;"},
         {'L', "_sfvFileName", STRING}}, nullptr};
const ClassDesc AsyncResponseSFVInfo{"org.drftpd.zipscript.common.sfv.AsyncResponseSFVInfo", 6406058825248844650LL,
        PLAIN, {{'L', "_sfv", "Lorg/drftpd/zipscript/common/sfv/SFVInfo;"}}, &AsyncResponse};

const ClassDesc AsyncResponseZipCRCInfo{"org.drftpd.zipscript.common.zip.AsyncResponseZipCRCInfo",
        -2857110828483579278LL, PLAIN, {{'Z', "_integrityOk", nullptr}}, &AsyncResponse};
const ClassDesc DizInfoClass{"org.drftpd.zipscript.common.zip.DizInfo", 6109075217074861016LL, PLAIN,
        {{'I', "_dizTotal", nullptr}, {'Z', "_dizValid", nullptr}, {'L', "_dizString", STRING}}, nullptr};
const ClassDesc AsyncResponseDizInfo{"org.drftpd.zipscript.common.zip.AsyncResponseDizInfo", 1020272664343492825L,
        PLAIN, {{'L', "_dizInfo", "Lorg/drftpd/zipscript/common/zip/DizInfo;"}}, &AsyncResponse};

const ClassDesc Id3TagClass{"org.drftpd.zipscript.common.mp3.ID3Tag", -3432000074018040206LL, PLAIN,
        {{'B', "_genre", nullptr}, {'B', "_track", nullptr}, {'L', "_album", STRING}, {'L', "_artist", STRING},
         {'L', "_comment", STRING}, {'L', "_title", STRING}, {'L', "_year", STRING}}, nullptr};
const ClassDesc Mp3InfoClass{"org.drftpd.zipscript.common.mp3.MP3Info", -4304391429057582170LL, PLAIN,
        {{'I', "_bitrate", nullptr}, {'F', "_runtime", nullptr}, {'L', "_encodingtype", STRING},
         {'L', "_id3tag", "Lorg/drftpd/zipscript/common/mp3/ID3Tag;"}, {'L', "_samplerate", STRING},
         {'L', "_stereoMode", STRING}}, nullptr};
const ClassDesc AsyncResponseMP3Info{"org.drftpd.zipscript.common.mp3.AsyncResponseMP3Info", 8071400306596231530LL,
        PLAIN, {{'L', "_mp3info", "Lorg/drftpd/zipscript/common/mp3/MP3Info;"}}, &AsyncResponse};
const ClassDesc VorbisTag{"org.drftpd.zipscript.common.flac.VorbisTag", -364753098971576457LL, PLAIN,
        {{'I', "_track", nullptr}, {'L', "_album", STRING}, {'L', "_artist", STRING}, {'L', "_genre", STRING},
         {'L', "_title", STRING}, {'L', "_year", STRING}}, nullptr};
const ClassDesc FlacInfoClass{"org.drftpd.zipscript.common.flac.FlacInfo", -964668791260210802LL, PLAIN,
        {{'I', "_channels", nullptr}, {'F', "_runtime", nullptr}, {'I', "_samplerate", nullptr},
         {'L', "_vorbisTag", "Lorg/drftpd/zipscript/common/flac/VorbisTag;"}}, nullptr};
const ClassDesc AsyncResponseFlacInfo{"org.drftpd.zipscript.common.flac.AsyncResponseFlacInfo",
        -8317674972428442172LL, PLAIN, {{'L', "_flacinfo", "Lorg/drftpd/zipscript/common/flac/FlacInfo;"}},
        &AsyncResponse};

#define INTEGER "Ljava/lang/Integer;"
const ClassDesc ImdbInfo{"org.drftpd.imdb.common.IMDBInfo", 5320735947055369802LL, PLAIN,
        {{'J', "_checksum", nullptr}, {'Z', "_foundMovie", nullptr}, {'L', "_country", STRING},
         {'L', "_director", STRING}, {'L', "_genres", STRING}, {'L', "_language", STRING},
         {'L', "_nfoFileName", STRING}, {'L', "_nfoURL", STRING}, {'L', "_plot", STRING}, {'L', "_rating", INTEGER},
         {'L', "_runtime", INTEGER}, {'L', "_score", INTEGER}, {'L', "_source", STRING}, {'L', "_title", STRING},
         {'L', "_votes", INTEGER}, {'L', "_year", INTEGER}}, nullptr};
const ClassDesc AsyncResponseIMDBInfo{"org.drftpd.imdb.common.AsyncResponseIMDBInfo", 6775720746277928632LL, PLAIN,
        {{'L', "_imdb", "Lorg/drftpd/imdb/common/IMDBInfo;"}}, &AsyncResponse};

const ClassDesc HashMap{"java.util.HashMap", 362498820763181265LL, CUSTOM,
        {{'F', "loadFactor", nullptr}, {'I', "threshold", nullptr}}, nullptr};
const ClassDesc MediaInfoClass{"org.drftpd.mediainfo.common.MediaInfo", -8980285556458208396LL, PLAIN,
        {{'J', "_actFileSize", nullptr}, {'J', "_calFileSize", nullptr}, {'J', "_checksum", nullptr},
         {'Z', "_sampleOk", nullptr}, {'L', "_audioInfos", "Ljava/util/ArrayList;"}, {'L', "_fileName", STRING},
         {'L', "_generalInfo", "Ljava/util/HashMap;"}, {'L', "_realFormat", STRING},
         {'L', "_subInfos", "Ljava/util/ArrayList;"}, {'L', "_uploadedFormat", STRING},
         {'L', "_videoInfos", "Ljava/util/ArrayList;"}}, nullptr};
const ClassDesc AsyncResponseMediaInfo{"org.drftpd.mediainfo.common.AsyncResponseMediaInfo", -2926343057392624429LL,
        PLAIN, {{'L', "_mediaInfo", "Lorg/drftpd/mediainfo/common/MediaInfo;"}}, &AsyncResponse};

constexpr uint8_t ENUM = java::SERIALIZABLE | java::ENUM;
const ClassDesc Enum{"java.lang.Enum", 0, ENUM, {}, nullptr};
const ClassDesc RarStatus{"org.drftpd.srr.common.RarVolumeHeaders$Status", 0, ENUM, {}, &Enum};
const ClassDesc RarVolumeHeaders{"org.drftpd.srr.common.RarVolumeHeaders", 1, PLAIN,
        {{'Z', "_recoveryRemoved", nullptr}, {'J', "_size", nullptr}, {'[', "_blocks", "[B"}, {'L', "_name", STRING},
         {'L', "_status", "Lorg/drftpd/srr/common/RarVolumeHeaders$Status;"}}, nullptr};
const ClassDesc AsyncResponseRarHeaders{"org.drftpd.srr.common.AsyncResponseRarHeaders", 4325398769792380417LL, PLAIN,
        {{'L', "_headers", "Lorg/drftpd/srr/common/RarVolumeHeaders;"}}, &AsyncResponse};
const ClassDesc AsyncResponseStoredFile{"org.drftpd.srr.common.AsyncResponseStoredFile", 1499275888702564140LL, PLAIN,
        {{'[', "_data", "[B"}}, &AsyncResponse};
const ClassDesc SampleStatus{"org.drftpd.srr.common.SampleResult$Status", 0, ENUM, {}, &Enum};
const ClassDesc SampleResultClass{"org.drftpd.srr.common.SampleResult", 1, PLAIN,
        {{'L', "_reason", STRING}, {'[', "_srs", "[B"},
         {'L', "_status", "Lorg/drftpd/srr/common/SampleResult$Status;"}}, nullptr};
const ClassDesc AsyncResponseSample{"org.drftpd.srr.common.AsyncResponseSample", -5825539425679409356LL, PLAIN,
        {{'L', "_result", "Lorg/drftpd/srr/common/SampleResult;"}}, &AsyncResponse};

const ClassDesc SpeedTestInfo{"org.drftpd.speedtestnet.common.SpeedTestInfo", -1760877603606731390LL, PLAIN,
        {{'F', "down", nullptr}, {'I', "latency", nullptr}, {'F', "up", nullptr}, {'L', "slaveName", STRING},
         {'L', "url", STRING}}, nullptr};
const ClassDesc AsyncResponseSpeedTestInfo{"org.drftpd.speedtestnet.common.AsyncResponseSpeedTestInfo",
        -958613140720042661LL, PLAIN, {{'L', "_speedtest", "Lorg/drftpd/speedtestnet/common/SpeedTestInfo;"}},
        &AsyncResponse};
const ClassDesc AsyncResponseSpeedTestServers{"org.drftpd.speedtestnet.common.AsyncResponseSpeedTestServers",
        7094147136538329494LL, PLAIN, {{'L', "_json", STRING}}, &AsyncResponse};

const ClassDesc &classOf(ErrorKind kind) {
    switch (kind) {
        case ErrorKind::IO: return IOException;
        case ErrorKind::FileNotFound: return FileNotFoundException;
        case ErrorKind::PermissionDenied: return PermissionDeniedException;
        case ErrorKind::FileExists: return FileExistsException;
        case ErrorKind::TransferFailed: return TransferFailedException;
        case ErrorKind::TransferSlow: return TransferSlowException;
        case ErrorKind::TransferDenied: return TransferDeniedException;
        case ErrorKind::Protocol: return ProtocolException;
        case ErrorKind::Other: break;
    }
    return Exception;
}

/** Starts a response: the class and the index of the command it answers. */
Writer response(const ClassDesc &desc, const std::string &index) {
    Writer w;
    w.object(desc);
    w.string(index);
    return w;
}

void writeStatus(Writer &w, const TransferStatus &s, const SlaveError *e);

void writeError(Writer &w, const SlaveError &e, const TransferStatus &status) {
    const ClassDesc &desc = classOf(e.kind);
    Writer::Handle self = w.object(desc);
    w.reference(self); // a Throwable without a cause is its own cause
    w.string(e.what());
    w.array(StackTrace, 0);
    w.null(); // no suppressed exceptions
    w.endBlockData();
    if (e.kind == ErrorKind::TransferFailed || e.kind == ErrorKind::TransferSlow) {
        writeStatus(w, status, nullptr);
    }
}

void writeStatus(Writer &w, const TransferStatus &s, const SlaveError *e) {
    w.object(TransferStatusClass);
    w.int64(s.checksum);
    w.int64(s.elapsed);
    w.boolean(s.finished);
    w.int64(s.transferred);
    if (e) {
        writeError(w, *e, s);
    } else {
        w.null();
    }
    w.object(TransferIndexClass);
    w.int32(s.index);
}

} // namespace

// ---- from the master ----

const std::string &Command::arg(size_t i) const {
    if (i >= args.size()) {
        throw SlaveError(ErrorKind::IO, "Missing argument " + std::to_string(i + 1) + " of the command " + name);
    }
    return args[i];
}

static std::string textOf(const java::ValuePtr &value) {
    if (value && value->kind != java::Value::String) {
        throw java::ProtocolError("A text was expected in a message of the master");
    }
    return value ? value->text : std::string();
}

std::optional<Command> asCommand(const java::ValuePtr &value) {
    if (!value || value->kind != java::Value::Object
            || (value->text != "org.drftpd.common.network.AsyncCommandArgument"
                && value->text != "org.drftpd.common.network.AsyncCommand")) {
        return std::nullopt;
    }
    Command c;
    c.index = textOf(value->fields["_index"]);
    c.name = textOf(value->fields["_name"]);
    if (java::ValuePtr args = value->fields["_args"]) {
        for (const java::ValuePtr &a : args->items) {
            c.args.push_back(textOf(a));
        }
    }
    return c;
}

std::vector<std::string> asStringList(const java::ValuePtr &value) {
    // Collections.unmodifiableList(ArrayList): the list is in the field "list", and again in "c"
    java::ValuePtr list = value;
    if (list && list->kind == java::Value::Object && list->fields.count("list")) {
        list = list->fields["list"];
    }
    if (!list || list->text != "java.util.ArrayList") {
        throw java::ProtocolError("The master did not send its list of protocols");
    }
    std::vector<std::string> strings;
    for (const java::ValuePtr &item : list->items) {
        strings.push_back(textOf(item));
    }
    return strings;
}

// ---- to the master ----

namespace message {

std::string slaveName(const std::string &name) {
    Writer w;
    w.string(name);
    return w.finish();
}

std::string handshake(bool ok, const std::string &error, const std::string &version, const std::string &commit,
                      const std::string &runtime, const std::optional<std::string> &dataAddresses) {
    Writer w;
    w.object(HandshakeWrapper);
    w.boolean(ok);
    if (dataAddresses) {
        w.string(*dataAddresses);
    } else {
        w.null();
    }
    w.string(commit);
    w.string(version);
    if (ok) {
        w.null();
    } else {
        writeError(w, SlaveError(ErrorKind::Protocol, error), {});
    }
    w.string(runtime);
    return w.finish();
}

std::string done(const std::string &index) {
    return response(AsyncResponse, index).finish();
}

std::string error(const std::string &index, const SlaveError &e) {
    Writer w = response(AsyncResponseException, index);
    writeError(w, e, {});
    return w.finish();
}

std::string maxPath(const std::string &index, int32_t length) {
    Writer w = response(AsyncResponseMaxPath, index);
    w.int32(length);
    return w.finish();
}

std::string checksum(const std::string &index, int64_t checksum) {
    Writer w = response(AsyncResponseChecksum, index);
    w.int64(checksum);
    return w.finish();
}

std::string sslCheck(const std::string &index, bool ready) {
    Writer w = response(AsyncResponseSSLCheck, index);
    w.boolean(ready);
    return w.finish();
}

std::string siteBot(const std::string &text) {
    Writer w = response(AsyncResponseSiteBotMessage, "SiteBotMessage");
    w.string(text);
    return w.finish();
}

std::string diskStatus(const DiskStatus &status) {
    Writer w = response(AsyncResponseDiskStatus, "DiskStatus");
    w.object(DiskStatusClass);
    w.int64(status.free);
    w.int64(status.total);
    return w.finish();
}

std::string transferStarted(const std::string &index, int32_t port, const TransferStatus &status) {
    Writer w = response(AsyncResponseTransfer, index);
    w.object(ConnectInfo);
    w.int32(port);
    w.object(TransferIndexClass);
    w.int32(status.index);
    writeStatus(w, status, nullptr);
    return w.finish();
}

std::string transferStatus(const TransferStatus &status) {
    Writer w = response(AsyncResponseTransferStatus, "TransferStatus");
    writeStatus(w, status, nullptr);
    return w.finish();
}

std::string transferError(const TransferStatus &status, const SlaveError &e) {
    Writer w = response(AsyncResponseTransferStatus, "TransferStatus");
    writeStatus(w, status, &e);
    return w.finish();
}

std::string remerge(const std::string &path, const std::vector<RemoteInode> &inodes, int64_t lastModified) {
    Writer w = response(AsyncResponseRemerge, "Remerge");
    w.int64(lastModified);
    w.object(ArrayList);
    w.int32(int32_t(inodes.size()));
    w.blockInt(int32_t(inodes.size()));
    for (const RemoteInode &i : inodes) {
        w.object(LightRemoteInode);
        w.boolean(i.directory);
        w.int64(i.lastModified);
        w.int64(i.length);
        w.string(i.name);
        w.string("drftpd");
        w.string("drftpd");
    }
    w.endBlockData();
    w.string(path);
    return w.finish();
}

std::string systemInfo(const std::string &index, const SystemInfo &s) {
    Writer w = response(AsyncResponseSystemInfo, index);
    w.object(SystemInfoClass);
    w.int32(s.processors);
    w.int64(s.freeMemory);
    w.int64(s.freeSwap);
    w.int64(-1);
    w.int64(s.memoryUsed);
    w.float64(s.processCpuLoad);
    w.int64(s.uptime);
    w.float64(s.cpuLoad);
    w.float64(s.loadAverage);
    w.int64(s.totalMemory);
    w.int64(s.totalSwap);
    w.string(s.version);
    w.null();
    w.string(s.runtime);
    w.string(s.osArch);
    w.string(s.osName);
    w.string(s.osVersion);
    w.object(ArrayList);
    w.int32(int32_t(s.roots.size()));
    w.blockInt(int32_t(s.roots.size()));
    for (const SystemInfo::Root &r : s.roots) {
        w.object(RootInfo);
        w.int64(r.free);
        w.int64(r.total);
        if (r.fsKey.empty()) {
            w.null();
        } else {
            w.string(r.fsKey);
        }
        w.string(r.path);
    }
    w.endBlockData();
    return w.finish();
}

std::string sfv(const std::string &index, const SfvInfo &sfv) {
    Writer w = response(AsyncResponseSFVInfo, index);
    w.object(SfvInfoClass);
    w.int64(sfv.checksum);
    w.object(CaseInsensitiveTreeMap);
    w.object(IgnoreCaseOrder);
    w.blockInt(int32_t(sfv.entries.size()));
    for (const auto &[name, crc] : sfv.entries) {
        w.string(name);
        w.object(Long);
        w.int64(crc);
    }
    w.endBlockData();
    w.string(sfv.fileName);
    return w.finish();
}

std::string zipCrc(const std::string &index, bool ok) {
    Writer w = response(AsyncResponseZipCRCInfo, index);
    w.boolean(ok);
    return w.finish();
}

std::string diz(const std::string &index, const DizInfo &diz) {
    Writer w = response(AsyncResponseDizInfo, index);
    w.object(DizInfoClass);
    w.int32(diz.total);
    w.boolean(diz.valid);
    if (diz.valid) {
        w.string(diz.text);
    } else {
        w.null();
    }
    return w.finish();
}

std::string mp3(const std::string &index, const std::optional<Mp3Info> &info) {
    Writer w = response(AsyncResponseMP3Info, index);
    if (!info) {
        w.null();
        return w.finish();
    }
    w.object(Mp3InfoClass);
    w.int32(info->bitrate);
    w.float32(info->runtime);
    w.string(info->encoding);
    if (info->tag) {
        w.object(Id3TagClass);
        w.byte(uint8_t(info->tag->genre));
        w.byte(uint8_t(info->tag->track));
        w.string(info->tag->album);
        w.string(info->tag->artist);
        w.string(info->tag->comment);
        w.string(info->tag->title);
        w.string(info->tag->year);
    } else {
        w.null();
    }
    w.string(info->sampleRate);
    w.string(info->stereoMode);
    return w.finish();
}

std::string flac(const std::string &index, const FlacInfo &info) {
    Writer w = response(AsyncResponseFlacInfo, index);
    w.object(FlacInfoClass);
    w.int32(info.channels);
    w.float32(info.runtime);
    w.int32(info.sampleRate);
    w.object(VorbisTag);
    w.int32(info.track);
    w.string(info.album);
    w.string(info.artist);
    w.string(info.genre);
    w.string(info.title);
    w.string(info.year);
    return w.finish();
}

std::string imdb(const std::string &index, const std::string &nfo, int64_t checksum,
                 const std::optional<std::string> &url) {
    static constexpr const char *UNKNOWN = "N|A"; // the master fills in the rest
    Writer w = response(AsyncResponseIMDBInfo, index);
    w.object(ImdbInfo);
    w.int64(checksum);
    w.boolean(false);
    for (int i = 0; i < 4; ++i) { // country, director, genres, language
        w.string(UNKNOWN);
    }
    w.string(nfo);
    if (url) {
        w.string(*url);
    } else {
        w.null();
    }
    w.string(UNKNOWN); // plot
    for (int i = 0; i < 4; ++i) { // rating, runtime, score, source
        w.null();
    }
    w.string(UNKNOWN); // title
    w.null();          // votes
    w.null();          // year
    return w.finish();
}

static void writeSection(Writer &w, const MediaInfo::Section &section) {
    w.object(HashMap);
    w.float32(0.75f);
    w.int32(0);
    w.blockInt(16); // buckets, Java makes its own choice
    w.blockInt(int32_t(section.size()));
    for (const auto &[key, value] : section) {
        w.string(key);
        w.string(value);
    }
    w.endBlockData();
}

static void writeSections(Writer &w, const std::vector<MediaInfo::Section> &sections) {
    w.object(ArrayList);
    w.int32(int32_t(sections.size()));
    w.blockInt(int32_t(sections.size()));
    for (const MediaInfo::Section &s : sections) {
        writeSection(w, s);
    }
    w.endBlockData();
}

std::string mediaInfo(const std::string &index, const std::optional<MediaInfo> &info) {
    Writer w = response(AsyncResponseMediaInfo, index);
    if (!info) {
        w.null();
        return w.finish();
    }
    w.object(MediaInfoClass);
    w.int64(info->fileSize);
    w.int64(info->calculatedSize);
    w.int64(0); // name and checksum are filled in by the master
    w.boolean(info->sampleOk);
    writeSections(w, info->audio);
    w.string("");
    if (info->general) {
        writeSection(w, *info->general);
    } else {
        w.null();
    }
    w.string(info->realFormat);
    writeSections(w, info->subtitles);
    w.string(info->uploadedFormat);
    writeSections(w, info->video);
    return w.finish();
}

std::string rarHeaders(const std::string &index, const RarHeaders &headers) {
    static const char *NAMES[] = {"OK", "RAR5", "NOT_RAR"};
    Writer w = response(AsyncResponseRarHeaders, index);
    w.object(RarVolumeHeaders);
    w.boolean(headers.recoveryRemoved);
    w.int64(headers.size);
    w.bytes(headers.blocks);
    w.string(headers.name);
    w.enumValue(RarStatus, NAMES[headers.status]);
    return w.finish();
}

std::string storedFile(const std::string &index, const std::string &data) {
    Writer w = response(AsyncResponseStoredFile, index);
    w.bytes(data);
    return w.finish();
}

std::string sample(const std::string &index, const SampleResult &result) {
    static const char *NAMES[] = {"OK", "NO_DATA", "BUSY"};
    Writer w = response(AsyncResponseSample, index);
    w.object(SampleResultClass);
    w.string(result.reason);
    if (result.status == SampleResult::Ok) {
        w.bytes(result.srs);
    } else {
        w.null();
    }
    w.enumValue(SampleStatus, NAMES[result.status]);
    return w.finish();
}

std::string speedTest(const std::string &index, const SpeedTestResult &result) {
    Writer w = response(AsyncResponseSpeedTestInfo, index);
    w.object(SpeedTestInfo);
    w.float32(result.down);
    w.int32(result.latency);
    w.float32(result.up);
    w.null(); // the master fills in the name of the slave
    if (result.url) {
        w.string(*result.url);
    } else {
        w.null();
    }
    return w.finish();
}

std::string speedTestServers(const std::string &index, const std::optional<std::string> &json) {
    Writer w = response(AsyncResponseSpeedTestServers, index);
    if (json) {
        w.string(*json);
    } else {
        w.null();
    }
    return w.finish();
}

} // namespace message

} // namespace drftpd
