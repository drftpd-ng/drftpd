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
#include "mirror.h"

#include <algorithm>
#include <iterator>
#include <sstream>

namespace drftpd {

namespace {

std::vector<std::string> wordsOf(const std::string &text) {
    std::istringstream in(text);
    return {std::istream_iterator<std::string>(in), {}};
}

/** <key>1, <key>2 and so on */
std::vector<Pattern> patternsOf(const Properties &config, const std::string &key) {
    std::vector<Pattern> all;
    for (int i = 1; auto text = config.find(key + std::to_string(i)); i++) {
        all.emplace_back(trim(*text));
    }
    return all;
}

bool matchesAny(const std::vector<Pattern> &patterns, const std::string &path) {
    return std::any_of(patterns.begin(), patterns.end(), [&](const Pattern &pattern) { return pattern.matches(path); });
}

} // namespace

bool Mirror::Rule::isFor(const std::string &path) const {
    return matchesAny(paths, path) && !matchesAny(excludedPaths, path);
}

void Mirror::load(Host &host) {
    reload();
    Commands &commands = _master.commands;
    commands.after("STOR", 100, [this](Call &call, Reply &reply) {
        if (reply.code == 226 && call.transfer) {
            mirror(call.transfer->path);
        }
    });
    commands.before("SITE DELSLAVE", 100, [this](Call &call) -> std::optional<Reply> {
        std::vector<std::string> words = call.words();
        for (const Rule &rule : settings()->rules) {
            for (const auto *names : {&rule.slaves, &rule.excludedSlaves}) {
                if (!words.empty() && std::find(names->begin(), names->end(), words[0]) != names->end()) {
                    return Reply(550, "Slave " + words[0]
                            + " is still referenced in Mirror configuration, not allowing delete");
                }
            }
        }
        return std::nullopt;
    });
    commands.before("SITE PRE", 10, [this](Call &call) { return stopJobsOf(call); });
    commands.after("SITE PRE", 10, [this](Call &call, Reply &reply) {
        int64_t delay = settings()->delay;
        if (reply.code == 250 && delay > 0) {
            std::lock_guard lock(_mutex);
            _toUnmirror.emplace_back(nowMillis() + delay, call.released);
        }
    });
    commands.add("Mirror.doSITE_UNMIRROR", [this](Call &call) -> Reply {
        User user = call.account();
        try {
            Entry directory = _master.files.get(user, resolvePath("/", call.required()));
            if (!directory.isDirectory()) {
                throw VfsError(VfsError::Invalid, directory.path + " is not a directory");
            }
            unmirror(directory, &user);
        } catch (const VfsError &e) {
            return {500, std::string("Failed getting requested directory: ") + e.what()};
        }
        return {200, "Directory successfully unmirrored!"};
    });
    host.every(std::chrono::seconds(5), [this] { unmirrorLater(); });
}

void Mirror::reload() {
    Properties config = Properties::loadConfig("plugins/mirror.conf");
    auto settings = std::make_shared<Settings>();
    settings->delay = parseLong(trim(config.get("pre.unmirror.time", "60"))) * 60000;
    for (int i = 1; auto copies = config.find(std::to_string(i) + ".nbrOfMirrors"); i++) {
        std::string number = std::to_string(i) + ".";
        try {
            Rule rule{int(parseLong(trim(*copies))), int(parseLong(trim(config.get(number + "priority", "3")))),
                      patternsOf(config, number + "path"), patternsOf(config, number + "excludePath"),
                      wordsOf(config.get(number + "slaves", "")), wordsOf(config.get(number + "excludeSlaves", ""))};
            if (rule.copies < 2 || rule.priority < 1) {
                throw std::runtime_error("nbrOfMirrors must be 2 or more, and priority 1 or more");
            }
            if (rule.paths.empty()) {
                logWarn("Number " + std::to_string(i) + " in mirror.conf has no " + number
                        + "path1, so it is for no files");
            }
            for (const auto *names : {&rule.slaves, &rule.excludedSlaves}) {
                for (const std::string &name : *names) {
                    if (!_master.slaves.find(name)) {
                        logWarn("There is no slave " + name + ", which number " + std::to_string(i)
                                + " in mirror.conf names");
                    }
                }
            }
            settings->rules.push_back(std::move(rule));
            if (auto exclude = config.find(number + "unmirrorExclude")) {
                settings->alwaysMirrored.emplace_back(trim(*exclude));
            }
        } catch (const std::exception &e) {
            logError("Number " + std::to_string(i) + " in mirror.conf is not used: " + e.what());
        }
    }
    std::lock_guard lock(_mutex);
    _settings = settings;
}

std::shared_ptr<const Mirror::Settings> Mirror::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

void Mirror::mirror(const std::string &path) const {
    auto settings = this->settings();
    std::optional<Entry> file = _master.vfs.find(path);
    auto rule = std::find_if(settings->rules.begin(), settings->rules.end(),
                             [&](const Rule &rule) { return rule.isFor(path); });
    if (!file || !file->isFile() || rule == settings->rules.end()) {
        return;
    }
    std::set<std::string> slaves(file->slaves.begin(), file->slaves.end());
    slaves.insert(rule->slaves.begin(), rule->slaves.end());
    if (rule->slaves.empty()) {
        for (const SlavePtr &slave : _master.slaves.all()) {
            slaves.insert(slave->name());
        }
        for (const std::string &name : rule->excludedSlaves) {
            slaves.erase(name);
        }
    }
    if (size_t(rule->copies) > slaves.size()) {
        logWarn("Not mirroring " + path + ": there are not enough slaves for it");
        return;
    }
    try {
        _jobs.add(path, slaves, rule->priority, rule->copies);
    } catch (const VfsError &) { // it is gone
    }
}

void Mirror::unmirror(const Entry &directory, const User *user) const {
    auto settings = this->settings();
    if (matchesAny(settings->alwaysMirrored, directory.path)) {
        return;
    }
    for (const Entry &entry : user ? _master.files.list(*user, directory.path) : _master.vfs.list(directory.path)) {
        if (entry.isDirectory()) {
            unmirror(entry, user);
        } else if (entry.isFile() && entry.slaves.size() > 1 && !matchesAny(settings->alwaysMirrored, entry.path)) {
            auto kept = std::find_if(entry.slaves.begin(), entry.slaves.end(), [&](const std::string &name) {
                SlavePtr slave = _master.slaves.find(name);
                return slave && slave->isAvailable();
            });
            kept = kept == entry.slaves.end() ? entry.slaves.begin() : kept;
            for (const std::string &name : entry.slaves) {
                if (name != *kept) {
                    _master.files.removeCopy(entry.path, name);
                }
            }
        }
    }
}

void Mirror::unmirrorLater() {
    std::vector<std::string> due;
    {
        std::lock_guard lock(_mutex);
        std::erase_if(_toUnmirror, [&](const auto &item) {
            if (item.first > nowMillis()) {
                return false;
            }
            due.push_back(item.second);
            return true;
        });
    }
    for (const std::string &path : due) {
        try {
            unmirror(_master.vfs.get(path), nullptr);
        } catch (const VfsError &e) {
            logInfo("No unmirror of " + path + ": " + e.what());
        }
    }
}

/** SITE PRE <release> <section>: what waits is not mirrored any more. */
std::optional<Reply> Mirror::stopJobsOf(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.size() != 2 || !_master.sections()->named(words[1], _master.vfs)) {
        return std::nullopt; // the command says what is wrong
    }
    std::string start = lowerCase(resolvePath(call.session.directory(), words[0]) + "/");
    for (const Jobs::Job &job : _jobs.all()) {
        if (!job.isRunning() && lowerCase(_master.vfs.pathOf(job.file)).starts_with(start)) {
            _jobs.stop(job.index);
        }
    }
    return std::nullopt;
}

} // namespace drftpd
