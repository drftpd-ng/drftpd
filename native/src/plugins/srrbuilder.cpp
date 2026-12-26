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

#include "srrbuilder.h"

#include "crc32.h"
#include "releases.h"
#include "session.h"
#include "srrfile.h"
#include "version.h"

#include <chrono>
#include <filesystem>

namespace drftpd {

namespace {

const std::string NUKE_CLASS = "org.drftpd.master.commands.nuke.metadata.NukeData";
constexpr int64_t MOST_DRAFTS = 64 << 20; // bytes of all that wait for another try
constexpr size_t MOST_SAMPLES = 4, MOST_SRS = 4 << 20;
constexpr std::chrono::seconds LONGEST_WAIT{30}; // of SITE SRR

/** No slave could answer now, but another time one may. */
struct TryLater : std::runtime_error {
    using std::runtime_error::runtime_error;
};

int64_t numberFrom(const Properties &config, const std::string &key, int fallback, int least, int most) {
    const std::string *value = config.find(key);
    if (!value) {
        return fallback;
    }
    std::string text = trim(*value);
    if (text.empty() || text.size() > 9 || text.find_first_not_of("0123456789") != std::string::npos
            || std::stoi(text) < least || std::stoi(text) > most) {
        throw std::runtime_error(key + " must be a number between " + std::to_string(least) + " and "
                                 + std::to_string(most) + ": " + text);
    }
    return std::stoi(text);
}

std::string dataOf(const java::ValuePtr &object, const char *field) {
    auto it = object->fields.find(field);
    return it != object->fields.end() && it->second ? it->second->data : "";
}

std::string textOf(const java::ValuePtr &object, const char *field) {
    auto it = object->fields.find(field);
    return it != object->fields.end() && it->second ? it->second->text : "";
}

bool isSample(const std::string &name) {
    for (const char *extension : {".mkv", ".mp4", ".m4v", ".avi"}) {
        if (hasExtension(name, extension)) {
            return true;
        }
    }
    return false;
}

} // namespace

// ---- the configuration ----

SrrBuilder::Settings::Settings(const Properties &config)
    : directory(trim(config.get("srr.dir", "srr"))),
      stored(trim(config.get("stored.include", "(?i).*\\.(nfo|sfv|jpg|png|cue|log|m3u)$"))),
      storedMost(numberFrom(config, "stored.max_kb", 512, 1, 8192) << 10),
      samplesMost(numberFrom(config, "samples.max_mb", 200, 1, 512) << 20),
      delay(numberFrom(config, "build.delay.seconds", 30, 0, 86400) * 1000),
      retryDelay(numberFrom(config, "retry.delay.seconds", 300, 10, 86400) * 1000),
      retries(int(numberFrom(config, "retry.max", 12, 0, 1000))) {
    for (int i = 1; const std::string *section = config.find("section." + std::to_string(i)); i++) {
        if (trim(*section).empty()) {
            throw std::runtime_error("section." + std::to_string(i) + " is empty");
        }
        sections.insert(lowerCase(trim(*section)));
    }
    if (directory.empty()) {
        throw std::runtime_error("srr.dir is empty");
    }
    std::string on = lowerCase(trim(config.get("samples.enabled", "false")));
    if (on != "true" && on != "false") {
        throw std::runtime_error("samples.enabled must be true or false: " + on);
    }
    samples = on == "true";
}

bool SrrBuilder::Settings::isStored(const std::string &name) const {
    return hasExtension(name, ".sfv") || stored.matches(name);
}

void SrrBuilder::load(Host &) {
    reload();
    _master.commands.add("SrrCommands.doSITE_SRR", [this](Call &call) { return command(call); });
    _master.commands.after("STOR", 200, [this](Call &call, Reply &reply) {
        if (reply.code == 226 && call.transfer) {
            afterUpload(call);
        }
    });
    _worker = std::thread([this] { work(); });
}

void SrrBuilder::reload() {
    std::shared_ptr<const Settings> settings;
    try {
        settings = std::make_shared<Settings>(Properties::loadConfig("plugins/srr.conf"));
    } catch (const std::runtime_error &e) {
        logError(std::string("No SRR files are made until srr.conf is right: ") + e.what());
    }
    std::lock_guard lock(_mutex);
    _settings = settings;
}

void SrrBuilder::unload() {
    {
        std::lock_guard lock(_mutex);
        _stopping = true;
    }
    _wake.notify_all();
    if (_worker.joinable()) {
        _worker.join();
    }
}

std::shared_ptr<const SrrBuilder::Settings> SrrBuilder::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

// ---- when they are made ----

/** Once the release is complete. */
void SrrBuilder::afterUpload(const Call &call) {
    auto settings = this->settings();
    if (!settings || settings->sections.empty()) {
        return;
    }
    const std::string directory = parentOf(call.transfer->path), name = nameOf(call.transfer->path);
    std::optional<Section> section = _master.sections()->of(directory);
    if (!section || !settings->sections.count(lowerCase(section->name))) {
        return;
    }
    try {
        Releases releases(_master);
        std::optional<Sfv> sfv = releases.sfv(directory);
        if (!sfv || (!sfv->entries.count(name) && !hasExtension(name, ".sfv"))
                || releases.status(*sfv, directory).missing() != 0
                || std::filesystem::exists(targetOf(directory, *settings))) {
            return;
        }
    } catch (const std::runtime_error &e) {
        logDebug("No SRR file for " + directory + ": " + e.what());
        return;
    }
    auto job = std::make_shared<Job>();
    job->directory = directory;
    job->isAutomatic = true;
    job->due = nowMillis() + settings->delay;
    add(job);
}

Reply SrrBuilder::command(Call &call) {
    std::string argument = trim(call.required());
    auto job = std::make_shared<Job>();
    try {
        Entry entry = _master.files.get(call.account(), resolvePath(call.session.directory(), argument));
        if (entry.isDirectory()) {
            job->directory = entry.path;
        }
    } catch (const VfsError &) {
        // gone, or never there
    }
    if (job->directory.empty()) {
        return {550, "No such directory: " + argument};
    }
    if (!settings()) {
        return {500, "SRR building is disabled: srr.conf is invalid, see the master log"};
    }
    std::future<Result> answer = job->answer.get_future();
    add(job);
    if (answer.wait_for(LONGEST_WAIT) != std::future_status::ready) {
        return {200, "SRR build of " + job->directory + " still running, see the master log"};
    }
    Result result = answer.get();
    return {result.status == Result::Built ? 200 : 550, "SRR " + job->directory + ": " + result.text()};
}

/** <srr.dir>/<section>/<path in the section>.srr */
std::string SrrBuilder::targetOf(const std::string &directory, const Settings &settings) const {
    std::optional<Section> section = _master.sections()->of(directory);
    if (!section || section->path == "/") {
        return srrPath(settings.directory, section ? section->name : "", directory);
    }
    return srrPath(settings.directory, section->name, directory.substr(section->path.size()));
}

void SrrBuilder::add(JobPtr job) {
    {
        std::lock_guard lock(_mutex);
        if (_stopping) {
            job->answer.set_value({Result::Failed, "the SRR plugin is stopping"});
            return;
        }
        if (job->isAutomatic && job->attempt == 0 && !_pending.insert(job->directory).second) {
            return;
        }
        if (job->draft) {
            int64_t bytes = job->draft->bytes();
            for (const JobPtr &other : _jobs) {
                bytes += other->draft ? other->draft->bytes() : 0;
            }
            if (bytes > MOST_DRAFTS) { // then it reads the release again
                job->draft = nullptr;
            }
        }
        _jobs.push_back(std::move(job));
    }
    _wake.notify_all();
}

void SrrBuilder::work() {
    std::unique_lock lock(_mutex);
    while (!_stopping) {
        auto next = std::min_element(_jobs.begin(), _jobs.end(),
                                     [](const JobPtr &a, const JobPtr &b) { return a->due < b->due; });
        if (next == _jobs.end()) {
            _wake.wait(lock);
        } else if (int64_t wait = (*next)->due - nowMillis(); wait > 0) {
            _wake.wait_for(lock, std::chrono::milliseconds(wait));
        } else {
            JobPtr job = *next;
            _jobs.erase(next);
            lock.unlock();
            run(job);
            lock.lock();
        }
    }
    for (const JobPtr &job : _jobs) {
        job->answer.set_value({Result::Failed, "the SRR plugin is stopping"});
    }
    _jobs.clear();
}

void SrrBuilder::run(const JobPtr &job) {
    auto settings = this->settings();
    Result result{Result::Failed, "srr.conf is invalid"};
    bool isLast = !job->isAutomatic || !settings || job->attempt >= settings->retries;
    try {
        if (settings) {
            result = attempt(*job, *settings, isLast);
        }
    } catch (const std::exception &e) {
        result = {Result::Failed, e.what()};
    }
    std::string text = "SRR " + job->directory + ": " + result.text();
    bool isUnfinished = result.status == Result::Retry || result.draft;
    if (result.status == Result::Failed || (isUnfinished && isLast)) {
        logWarn(text);
    } else {
        logInfo(text);
    }
    if (isUnfinished && !isLast) {
        logInfo("SRR " + job->directory + ": next try in " + std::to_string(settings->retryDelay / 1000) + " seconds");
        job->attempt++;
        job->due = nowMillis() + settings->retryDelay;
        add(job);
        return;
    }
    if (job->isAutomatic) {
        std::lock_guard lock(_mutex);
        _pending.erase(job->directory);
    }
    result.draft = nullptr;
    job->answer.set_value(std::move(result));
}

// ---- one release ----

std::string SrrBuilder::Result::text() const {
    static const char *const NAMES[] = {"BUILT", "SKIPPED_NUKED", "SKIPPED_RAR5", "NO_SFV",
                                        "NO_RAR", "RETRY",         "KEPT",         "FAILED"};
    return std::string(NAMES[status]) + ": " + message;
}

int64_t SrrBuilder::Draft::bytes() const {
    size_t bytes = 256 * (files.size() + volumes.size());
    for (const Volume &volume : volumes) {
        bytes += volume.blocks.size();
    }
    for (const Contents *contents : {&stored, &samples}) {
        for (const auto &[name, content] : *contents) {
            bytes += content.size();
        }
    }
    return int64_t(bytes);
}

SrrBuilder::Result SrrBuilder::attempt(Job &job, const Settings &settings, bool isLast) {
    if (job.target.empty()) {
        job.target = targetOf(job.directory, settings);
    }
    auto kept = [&](const std::string &why) {
        return Result{Result::Kept, job.target + " stays as it is: " + why};
    };
    auto isTaken = [&] { return job.isAutomatic && std::filesystem::exists(job.target); };
    if (!job.isWritten) {
        const std::string taken = "it was written by somebody else meanwhile";
        if (isTaken()) {
            return kept(taken);
        }
        Result result = build(job.directory, settings, nullptr);
        if (result.status != Result::Built) {
            return result;
        }
        if (isTaken()) {
            return kept(taken);
        }
        try {
            return write(job, std::move(result));
        } catch (const std::runtime_error &e) {
            return {Result::Failed, e.what()};
        }
    }
    // It is there, but samples were missing
    if (!isAsWritten(job)) {
        return kept("it was replaced or removed meanwhile");
    }
    Result result = build(job.directory, settings, job.draft);
    if (result.status == Result::Retry && !isLast) {
        return result;
    }
    if (result.status != Result::Built) {
        return kept(result.message);
    }
    job.draft = result.draft;
    if (job.draft && !isLast) {
        return {Result::Retry, result.message};
    }
    if (result.samples <= job.samples) {
        return kept(result.message);
    }
    try {
        return write(job, std::move(result));
    } catch (const std::runtime_error &e) {
        return kept(std::string("cannot replace it: ") + e.what());
    }
}

bool SrrBuilder::isAsWritten(const Job &job) {
    try {
        std::string content = readFile(job.target);
        return content.size() == job.size && crc32(0, content.data(), content.size()) == job.checksum;
    } catch (const std::runtime_error &) {
        return false;
    }
}

SrrBuilder::Result SrrBuilder::write(Job &job, Result result) const {
    std::filesystem::create_directories(std::filesystem::path(job.target).parent_path());
    replaceFile(job.target, result.srr);
    job.isWritten = true;
    job.size = result.srr.size();
    job.checksum = crc32(0, result.srr.data(), result.srr.size());
    job.samples = result.samples;
    job.draft = result.draft;
    result.message += ", written to " + job.target;
    return result;
}

SrrBuilder::Result SrrBuilder::build(const std::string &directory, const Settings &settings,
                                     const std::shared_ptr<Draft> &before) {
    try {
        if (_master.vfs.metadata(directory, NUKE_CLASS, "nuke")) {
            return {Result::SkippedNuked, directory + " is nuked"};
        }
        std::shared_ptr<Draft> draft = before;
        Result result = read(directory, settings, draft);
        return result.status == Result::Built ? finish(directory, settings, draft) : result;
    } catch (const TryLater &e) {
        return {Result::Retry, e.what()};
    } catch (const std::exception &e) {
        return {Result::Failed, e.what()};
    }
}

/** All but the samples. The draft from before stays when the files are still the same. */
SrrBuilder::Result SrrBuilder::read(const std::string &directory, const Settings &settings,
                                    std::shared_ptr<Draft> &draft) {
    Sizes files;
    std::string sfv;
    int sfvs = 0;
    for (const Entry &file : _master.vfs.list(directory)) {
        if (file.isFile()) {
            files[file.name] = file.size;
            if (hasExtension(file.name, ".sfv")) {
                sfv = file.name;
                ++sfvs;
            }
        }
    }
    if (draft && draft->files == files) {
        return {Result::Built, ""};
    }
    if (sfvs != 1) {
        return sfvs == 0 ? Result{Result::NoSfv, "no SFV in " + directory}
                         : Result{Result::Failed, "more than one SFV in " + directory};
    }
    draft = std::make_shared<Draft>();
    draft->files = files;
    for (const auto &[name, size] : files) {
        if (!settings.isStored(name)) {
            continue;
        }
        if (size > settings.storedMost) {
            if (name == sfv) {
                return {Result::Failed, "SFV " + name + " is above stored.max_kb"};
            }
            logInfo("SRR " + directory + ": without " + name + ", " + std::to_string(size)
                    + " bytes is above stored.max_kb");
            continue;
        }
        draft->stored[name] = ask(joinPath(directory, name), "srrStoredFile", {std::to_string(settings.storedMost)},
                                  "_data")->data;
    }
    std::vector<std::string> volumes = rarVolumesOf(draft->stored[sfv]);
    if (volumes.empty()) {
        return {Result::NoRar, "no RAR volume listed in " + sfv};
    }
    for (const std::string &volume : volumes) {
        if (!files.count(volume)) {
            return {Result::Failed, "volume " + volume + " listed in the SFV is missing"};
        }
    }
    for (const std::string &volume : volumes) {
        java::ValuePtr headers = ask(joinPath(directory, volume), "srrRarHeaders", {}, "_headers");
        std::string status = textOf(headers, "_status");
        if (status == "RAR5") {
            return {Result::SkippedRar5, directory + " uses RAR 5 volumes (" + volume + "), not supported yet"};
        }
        if (status != "OK") {
            return {Result::Failed, volume + " is not a RAR volume"};
        }
        draft->volumes.push_back({volume, dataOf(headers, "_blocks"), headers->numbers["_recoveryRemoved"] != 0});
    }
    return {Result::Built, ""};
}

SrrBuilder::Result SrrBuilder::finish(const std::string &directory, const Settings &settings,
                                      const std::shared_ptr<Draft> &draft) {
    std::string summary = std::to_string(draft->volumes.size()) + " volumes, " + std::to_string(draft->stored.size())
            + " stored files";
    std::vector<std::string> missing;
    if (settings.samples) {
        missing = readSamples(directory, settings, *draft);
    }
    std::string note = missing.empty() ? "" : ", " + std::to_string(missing.size()) + " samples missing ("
            + join(missing, "; ") + ")";
    std::shared_ptr<Draft> next = missing.empty() ? nullptr : draft;
    if (settings.samples && !draft->samples.empty()) {
        try {
            return {Result::Built, summary + ", " + std::to_string(draft->samples.size()) + " samples" + note,
                    assemble(*draft, true), draft->samples.size(), next};
        } catch (const std::runtime_error &e) {
            logWarn("SRR " + directory + ": without samples: " + e.what());
            next = nullptr;
            note.clear();
        }
    }
    return {Result::Built, summary + note, assemble(*draft, false), 0, next};
}

std::string SrrBuilder::assemble(const Draft &draft, bool withSamples) {
    const std::string version = DRFTPD_VERSION;
    SrrWriter writer(version.starts_with("DrFTPD") ? version : "DrFTPD " + version);
    Contents files = draft.stored;
    if (withSamples) {
        files.insert(draft.samples.begin(), draft.samples.end());
    }
    for (const auto &[name, content] : files) {
        writer.addFile(name, content);
    }
    for (const Volume &volume : draft.volumes) {
        writer.addVolume(volume.name, volume.blocks, volume.recoveryRemoved);
    }
    return writer.content();
}

// ---- the samples ----

std::vector<std::string> SrrBuilder::readSamples(const std::string &directory, const Settings &settings,
                                                 Draft &draft) {
    std::map<std::string, Entry> files; // by their path in the release
    for (const Entry &below : _master.vfs.list(directory)) {
        if (below.isDirectory() && compareIgnoreCase(below.name, "sample") == 0) {
            for (const Entry &file : _master.vfs.list(below.path)) {
                if (file.isFile() && isSample(file.name)) {
                    files.emplace(below.name + "/" + file.name, file);
                }
            }
        }
    }
    std::vector<std::string> missing;
    for (const auto &[path, file] : files) {
        if (draft.done.count(path)) {
            continue;
        }
        std::string srs = path.substr(0, path.rfind('.')) + ".srs", problem;
        if (file.size > settings.samplesMost) {
            problem = std::to_string(file.size) + " bytes is above samples.max_mb";
        } else if (draft.samples.count(srs)) {
            problem = "there is already a " + srs;
        } else if (!draft.asked.count(path) && draft.asked.size() >= MOST_SAMPLES) {
            problem = "more than " + std::to_string(MOST_SAMPLES) + " samples";
        } else {
            draft.asked.insert(path);
            try {
                if (file.uploading) {
                    throw TryLater(file.path + " is still being uploaded");
                }
                java::ValuePtr sample = ask(file.path, "srrSample", {std::to_string(settings.samplesMost)}, "_result");
                std::string status = textOf(sample, "_status");
                problem = textOf(sample, "_reason");
                if (status == "BUSY") {
                    throw TryLater(problem);
                }
                if (status == "OK") {
                    std::string content = dataOf(sample, "_srs");
                    if (content.size() <= MOST_SRS) {
                        draft.samples[srs] = content;
                    } else {
                        problem = "the slave sent too much data";
                    }
                }
            } catch (const TryLater &e) {
                missing.push_back(path + ": " + e.what());
                continue;
            } catch (const std::runtime_error &e) {
                problem = e.what();
            }
        }
        draft.done.insert(path);
        if (!problem.empty()) {
            logInfo("SRR " + directory + ": without " + path + ": " + problem);
        }
    }
    return missing;
}

// ---- the slaves ----

java::ValuePtr SrrBuilder::ask(const std::string &path, const std::string &command,
                               const std::vector<std::string> &more, const char *field) {
    Entry file = _master.vfs.get(path);
    if (!file.isFile()) {
        throw std::runtime_error(file.name + " is not a file");
    }
    std::vector<std::string> args{file.path}, tooOld;
    args.insert(args.end(), more.begin(), more.end());
    std::vector<SlavePtr> slaves = _master.slaves.available(file.slaves);
    if (slaves.empty()) {
        throw TryLater("no online slave holds " + file.path);
    }
    std::string notThere;
    bool isUnreachable = false;
    for (const SlavePtr &slave : slaves) {
        try {
            java::ValuePtr answer = slave->request(command, args);
            if (answer && answer->fields[field]) {
                return answer->fields[field];
            }
            throw std::runtime_error(slave->name() + " did not answer " + command);
        } catch (const SlaveUnavailable &) {
            isUnreachable = true;
        } catch (const SlaveFailure &e) {
            if (e.kind == SlaveFailure::TimedOut) {
                isUnreachable = true;
            } else if (e.kind == SlaveFailure::NotFound) {
                notThere = e.what();
            } else if (e.kind == SlaveFailure::Unsupported) {
                tooOld.push_back(slave->name());
            } else {
                throw std::runtime_error(slave->name() + ": " + e.what());
            }
        }
    }
    if (!isUnreachable && !tooOld.empty()) {
        throw std::runtime_error("slave " + join(tooOld, ", ") + " runs an older version that cannot do this, update it");
    }
    if (isUnreachable) {
        throw TryLater("no online slave answered for " + file.path);
    }
    throw std::runtime_error(file.path + " is missing on its slaves: " + notThere);
}

} // namespace drftpd
