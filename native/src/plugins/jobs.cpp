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
#include "jobs.h"

#include <algorithm>
#include <poll.h>

namespace drftpd {

namespace {

bool contains(const std::vector<std::string> &all, const std::string &one) {
    return std::find(all.begin(), all.end(), one) != all.end();
}

int numberFrom(const std::string &word) {
    try {
        int64_t number = parseLong(word);
        if (number >= INT32_MIN && number <= INT32_MAX) {
            return int(number);
        }
    } catch (const std::invalid_argument &) {
    }
    throw ImproperUsage();
}

} // namespace

void Jobs::load(Host &host) {
    reload();
    Commands &commands = _master.commands;
    commands.add("JobManagerCommandHandler.doADDJOB", [this](Call &call) { return addJob(call); });
    commands.add("JobManagerCommandHandler.doLISTJOBS", [this](Call &call) { return listJobs(call, false); });
    commands.add("JobManagerCommandHandler.doLISTRUNNINGJOBS", [this](Call &call) { return listJobs(call, true); });
    commands.add("JobManagerCommandHandler.doREMOVEJOB", [this](Call &call) { return removeJobs(call); });
    commands.add("JobManagerCommandHandler.doREMOVEJOBS", [this](Call &) {
        for (const Job &job : all()) {
            if (!job.isRunning()) {
                stop(job.index);
            }
        }
        return replies::ok().add("Removing all non transfering jobs");
    });
    commands.add("JobManagerCommandHandler.doSTARTJOBS", [this](Call &) {
        std::lock_guard lock(_mutex);
        _isStopped = false;
        return Reply(200, "JobTransfers will now start");
    });
    commands.add("JobManagerCommandHandler.doSTOPJOBS", [this](Call &) {
        std::lock_guard lock(_mutex);
        _isStopped = true;
        return Reply(200, "All JobTransfers will stop after their current transfer");
    });
    host.every(std::chrono::milliseconds(500), [this] { startWorker(); });
}

void Jobs::reload() {
    Properties config = Properties::loadConfig("plugins/jobs.conf");
    int64_t seconds = parseLong(trim(config.get("sleepSeconds", "30")));
    std::lock_guard lock(_mutex);
    _comparesChecksums = trim(config.get("useCRC", "true")) == "true";
    _encrypts = trim(config.get("useSSLTransfers", "true")) == "true";
    _interval = seconds <= 0 ? 500 : std::min<int64_t>(seconds, 86400) * 1000;
    _nextStart = 0;
}

void Jobs::unload() {
    std::list<std::future<void>> workers;
    std::vector<std::shared_ptr<SlaveTransfer>> transfers;
    {
        std::lock_guard lock(_mutex);
        _isEnding = true;
        workers.swap(_workers);
        for (const JobPtr &job : _jobs) {
            transfers.insert(transfers.end(), {job->sending, job->receiving});
        }
    }
    for (const auto &transfer : transfers) {
        if (transfer) {
            transfer->abort("The master is shutting down");
        }
    }
    workers.clear(); // waits for them
}

// ---- the list ----

int64_t Jobs::add(const std::string &path, const std::set<std::string> &destinations, int priority, int copies) {
    if (copies < 1 || size_t(copies) > destinations.size()) {
        throw std::invalid_argument("The number of copies must be from 1 to the number of slaves");
    }
    auto job = std::make_shared<Job>();
    job->file = _master.vfs.fileAt(path);
    job->destinations = destinations;
    job->priority = priority;
    job->copies = copies;
    std::lock_guard lock(_mutex);
    for (const JobPtr &other : _jobs) {
        if (other->file == job->file && other->destinations == destinations && other->copies == copies
                && other->priority == priority && !other->isRunning()) {
            return other->index;
        }
    }
    job->index = ++_lastIndex;
    auto after = std::find_if(_jobs.begin(), _jobs.end(), [&](const JobPtr &j) { return j->priority < priority; });
    _jobs.insert(after, job);
    return job->index;
}

std::vector<Jobs::Job> Jobs::all() const {
    std::vector<Job> jobs;
    {
        std::lock_guard lock(_mutex);
        for (const JobPtr &job : _jobs) {
            jobs.push_back(*job);
        }
    }
    std::sort(jobs.begin(), jobs.end(), [](const Job &a, const Job &b) { return a.index < b.index; });
    return jobs;
}

size_t Jobs::count(const std::set<int64_t> &indexes) const {
    std::lock_guard lock(_mutex);
    return size_t(std::count_if(_jobs.begin(), _jobs.end(),
                                [&](const JobPtr &job) { return indexes.count(job->index) != 0; }));
}

void Jobs::stop(int64_t index) {
    std::shared_ptr<SlaveTransfer> sending, receiving;
    {
        std::lock_guard lock(_mutex);
        auto it = std::find_if(_jobs.begin(), _jobs.end(), [&](const JobPtr &job) { return job->index == index; });
        if (it == _jobs.end()) {
            return;
        }
        (*it)->isStopped = true;
        sending = (*it)->sending;
        receiving = (*it)->receiving;
        _jobs.erase(it);
    }
    for (const auto &transfer : {sending, receiving}) {
        if (transfer) {
            transfer->abort("The job was removed");
        }
    }
}

// ---- the work ----

void Jobs::startWorker() {
    std::lock_guard lock(_mutex);
    std::erase_if(_workers, [](const std::future<void> &worker) {
        return worker.wait_for(std::chrono::seconds(0)) == std::future_status::ready;
    });
    if (_isStopped || _isEnding || _jobs.empty() || nowMillis() < _nextStart) {
        return;
    }
    _nextStart = nowMillis() + _interval;
    _workers.push_back(std::async(std::launch::async, [this] {
        try {
            work();
        } catch (const std::exception &e) {
            logError(std::string("A job failed: ") + e.what());
        }
    }));
}

void Jobs::work() {
    for (;;) {
        std::vector<JobPtr> done;
        JobPtr job = next(done);
        for (const JobPtr &each : done) {
            finish(*each);
        }
        if (!job) {
            return;
        }
        bool isCopied = false;
        try {
            isCopied = copy(*job);
        } catch (const std::exception &e) {
            logError("Could not copy a file from " + job->source + " to " + job->target + ": " + e.what());
        }
        std::lock_guard lock(_mutex);
        job->source.clear();
        job->target.clear();
        job->sending = job->receiving = nullptr;
        job->notBefore = isCopied ? 0 : nowMillis() + _interval;
    }
}

Jobs::JobPtr Jobs::next(std::vector<JobPtr> &done) {
    std::lock_guard lock(_mutex);
    if (_isStopped || _isEnding) {
        return nullptr;
    }
    std::vector<SlavePtr> available = _master.slaves.available();
    for (auto it = _jobs.begin(); it != _jobs.end();) {
        JobPtr job = *it;
        if (job->isRunning()) {
            ++it;
            continue;
        }
        std::optional<Entry> file = _master.vfs.find(job->file);
        auto copies = !file ? 0 : std::count_if(file->slaves.begin(), file->slaves.end(), [&](const std::string &name) {
            return job->destinations.count(name);
        });
        if (!file || copies >= job->copies) {
            if (file) {
                done.push_back(job);
            }
            it = _jobs.erase(it);
            continue;
        }
        ++it;
        if (file->uploading || job->notBefore > nowMillis()) {
            continue;
        }
        std::vector<SlavePtr> sources, targets;
        for (const SlavePtr &slave : available) {
            if (contains(file->slaves, slave->name())) {
                sources.push_back(slave);
            } else if (job->destinations.count(slave->name()) && !slave->isRemerging()) {
                targets.push_back(slave);
            }
        }
        if (sources.empty() || targets.empty()) {
            continue;
        }
        SlavePtr source = _master.selection("jobdown")->choose(sources, {Direction::Download, file->path}, _master.vfs);
        SlavePtr target = source ? _master.selection("jobup")->choose(targets, {Direction::Upload, file->path},
                                                                      _master.vfs) : nullptr;
        if (target) {
            job->source = source->name();
            job->target = target->name();
            return job;
        }
    }
    return nullptr;
}

void Jobs::finish(const Job &job) {
    std::optional<Entry> file = _master.vfs.find(job.file);
    if (!file) {
        return;
    }
    std::vector<std::string> kept;
    for (const std::string &name : file->slaves) {
        if (job.destinations.count(name)) {
            kept.push_back(name);
        } else {
            _master.files.removeCopy(file->path, name);
        }
    }
    // Too many of the others, too: first those that nobody can use now
    std::stable_partition(kept.begin(), kept.end(), [&](const std::string &name) {
        SlavePtr slave = _master.slaves.find(name);
        return !slave || !slave->isAvailable();
    });
    for (size_t i = 0; i + size_t(job.copies) < kept.size(); i++) {
        _master.files.removeCopy(file->path, kept[i]);
    }
}

bool Jobs::copy(Job &job) {
    const std::string path = _master.vfs.pathOf(job.file);
    if (path.empty()) {
        return false;
    }
    logInfo("Sending " + path + " from " + job.source + " to " + job.target);
    int64_t checksum = 0;
    Outcome outcome = transfer(job, path, checksum);
    SlavePtr target = _master.slaves.find(job.target);
    if (outcome == Outcome::SourceHasNoFile) {
        logWarn("Slave " + job.source + " does not have " + path);
        _master.vfs.removeSlave(path, job.source);
    }
    if (outcome == Outcome::TargetHasFile && target && hasSameFile(*target, path, checksum)) {
        outcome = Outcome::Copied;
    }
    if (outcome == Outcome::Copied && _master.vfs.addCopy(job.file, path, job.target)) {
        return true;
    }
    // What came is no use, but there can be a new file with that name by now
    std::optional<Entry> now = _master.vfs.find(path);
    if (!now || !contains(now->slaves, job.target)) {
        _master.slaves.deleteFile(path, {job.target});
    }
    return false;
}

Jobs::Outcome Jobs::transfer(Job &job, const std::string &path, int64_t &checksum) {
    SlavePtr source = _master.slaves.find(job.source), target = _master.slaves.find(job.target);
    if (!source || !target) {
        return source ? Outcome::TargetFailed : Outcome::SourceFailed;
    }
    bool encrypts, compares;
    {
        std::lock_guard lock(_mutex);
        encrypts = _encrypts;
        compares = _comparesChecksums;
    }
    if (std::optional<Entry> file = _master.vfs.find(job.file)) {
        checksum = file->checksum;
    }
    std::shared_ptr<SlaveTransfer> receiving, sending;
    auto abort = [&](const std::string &reason) {
        for (const auto &transfer : {sending, receiving}) {
            if (transfer) {
                transfer->abort(reason);
            }
        }
    };
    bool isAtSource = false; // what is being done
    try {
        std::optional<Address> address = target->passiveAddress(AF_INET);
        address = address ? address : target->passiveAddress(AF_INET6);
        if (!address) {
            throw SlaveFailure(SlaveFailure::Failed, "no address to connect to");
        }
        receiving = target->listen(encrypts, false, address->family());
        isAtSource = true;
        sending = source->connect(*address, receiving->port(), encrypts, true);
        {
            std::lock_guard lock(_mutex);
            job.sending = sending;
            job.receiving = receiving;
            if (job.isStopped || _isEnding) {
                throw SlaveFailure(SlaveFailure::Failed, "the job was removed");
            }
        }
        isAtSource = false;
        receiving->start(Direction::Upload, path, 'I', 0, "*@*", 0, 0);
        isAtSource = true;
        sending->start(Direction::Download, path, 'I', 0, "*@*", 0, 0);
    } catch (const std::exception &e) {
        logError("Could not send " + path + " from " + job.source + " to " + job.target + ", "
                 + (isAtSource ? job.source : job.target) + ": " + e.what());
        abort("The other slave had an error");
        auto failure = dynamic_cast<const SlaveFailure *>(&e);
        SlaveFailure::Kind kind = failure ? failure->kind : SlaveFailure::Failed;
        return isAtSource ? (kind == SlaveFailure::NotFound ? Outcome::SourceHasNoFile : Outcome::SourceFailed)
                          : (kind == SlaveFailure::Exists ? Outcome::TargetHasFile : Outcome::TargetFailed);
    }

    std::optional<Outcome> failure; // the first one
    for (bool isSent = false, isReceived = false; !isSent || !isReceived;) {
        pollfd ends[] = {{isSent ? -1 : sending->endedFd(), POLLIN, 0},
                         {isReceived ? -1 : receiving->endedFd(), POLLIN, 0}};
        poll(ends, 2, 1000);
        SlaveTransfer::Status sent = sending->status(), received = receiving->status();
        isSent = sent.finished;
        isReceived = received.finished;
        if (!failure && (sent.failed || received.failed)) {
            // When one ends the other fails, too: what the target says about a file that it has comes first
            failure = received.failed && received.isExisting ? Outcome::TargetHasFile
                    : sent.failed && sent.isMissing ? Outcome::SourceHasNoFile
                    : received.failed ? Outcome::TargetFailed : Outcome::SourceFailed;
            logError("Could not send " + path + " from " + job.source + " to " + job.target + ": "
                     + (received.failed ? received.error : sent.error));
            abort("The other slave had an error");
        }
    }
    if (failure) {
        return *failure;
    }
    int64_t sent = sending->status().checksum, received = receiving->status().checksum;
    if (compares && sent != 0 && received != 0 && sent != received) {
        logError("The checksum of " + path + " from " + job.source + " to " + job.target + " does not match");
        return Outcome::TargetFailed;
    }
    if (sent != 0 && checksum == 0 && _master.vfs.pathOf(job.file) == path) {
        _master.vfs.setChecksum(path, sent);
    }
    return Outcome::Copied;
}

bool Jobs::hasSameFile(const Slave &slave, const std::string &path, int64_t checksum) const {
    try {
        int64_t other = const_cast<Slave &>(slave).checksum(path);
        return checksum != 0 && other == checksum;
    } catch (const std::exception &e) {
        logWarn("Could not get the checksum of " + path + " from " + slave.name() + ": " + e.what());
        return false;
    }
}

// ---- the commands ----

std::string Jobs::text(const Job &job) const {
    std::string slaves;
    for (const std::string &name : job.destinations) {
        slaves += (slaves.empty() ? "" : ",") + name;
    }
    return "Job[index=" + std::to_string(job.index) + ",file=" + _master.vfs.pathOf(job.file) + ",dest=[" + slaves
            + "],transferNum=" + std::to_string(job.copies) + ",priority=" + std::to_string(job.priority) + "]";
}

/** <file> <priority> <copies> <slave>... */
Reply Jobs::addJob(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    Entry file;
    try {
        file = _master.files.get(call.account(), resolvePath(call.session.directory(), words[0]));
    } catch (const VfsError &) {
        return {500, "File does not exist"};
    }
    if (!file.isFile() || words.size() < 4) {
        throw ImproperUsage();
    }
    Reply reply = replies::ok();
    int priority = numberFrom(words[1]), copies = numberFrom(words[2]);
    std::set<std::string> destinations;
    for (size_t i = 3; i < words.size(); i++) {
        if (_master.slaves.find(words[i])) {
            destinations.insert(words[i]);
        } else {
            reply.add(words[i] + " was not found, cannot add to destination slave list");
        }
    }
    if (destinations.empty()) {
        throw ImproperUsage();
    }
    int64_t index;
    try {
        index = add(file.path, destinations, priority, copies);
    } catch (const std::invalid_argument &e) {
        return {501, e.what()};
    }
    for (const Job &job : all()) {
        if (job.index == index) {
            reply.add(call.session.text("addjob.success", {{"job", text(job)}}));
        }
    }
    return reply;
}

Reply Jobs::listJobs(Call &call, bool onlyRunning) const {
    Reply reply = replies::ok();
    std::vector<Job> jobs = all();
    for (const Job &job : jobs) {
        Values values{{"job", onlyRunning ? _master.vfs.pathOf(job.file) : text(job)},
                      {"count", std::to_string(job.index)}};
        if (!job.isRunning()) {
            if (!onlyRunning) {
                reply.add(call.session.text("listjobwaiting", values));
            }
            continue;
        }
        SlaveTransfer::Status sent, received;
        if (job.sending && job.receiving) {
            sent = job.sending->status();
            received = job.receiving->status();
        }
        std::optional<Entry> file = _master.vfs.find(job.file);
        values["speed"] = formatBytes((sent.speed() + received.speed()) / 2);
        values["progress"] = formatBytes((sent.transferred + received.transferred) / 2);
        values["total"] = formatBytes(file ? file->size : 0);
        values["srcslave"] = job.source;
        values["destslave"] = job.target;
        reply.add(call.session.text("listjobrunning", values));
    }
    return reply.add(call.session.text("sizeofjobs", {{"total", std::to_string(jobs.size())}}));
}

/** <index> or <from>-<to>, more than once */
Reply Jobs::removeJobs(Call &call) {
    call.required();
    std::vector<std::pair<int64_t, int64_t>> ranges;
    for (const std::string &word : call.words()) {
        size_t dash = word.find('-');
        int low = numberFrom(word.substr(0, dash));
        int high = dash == std::string::npos ? low : numberFrom(word.substr(dash + 1));
        if (low < 1 || high < low) {
            throw ImproperUsage();
        }
        ranges.emplace_back(low, high);
    }
    Reply reply = replies::ok();
    for (const Job &job : all()) {
        if (std::any_of(ranges.begin(), ranges.end(),
                        [&](const auto &range) { return range.first <= job.index && job.index <= range.second; })) {
            stop(job.index);
            reply.add(call.session.text("removejob.success", {{"job", text(job)}}));
        }
    }
    return reply;
}

} // namespace drftpd
