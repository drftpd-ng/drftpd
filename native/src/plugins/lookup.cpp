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
#include "lookup.h"

#include "http.h"

#include <algorithm>
#include <random>

namespace drftpd {

LookupSettings::LookupSettings(const Properties &config, const std::string &barPrefix, int start, int end)
        : raceSections(config.list("race.section")), sdSections(config.list("search.sd.section")),
          hdSections(config.list("search.hd.section")), searchesReleases(config.isTrue("search.release", false)),
          startDelay(start), endDelay(end), hasBar(config.isTrue(barPrefix + ".enabled", true)),
          barIsDirectory(config.isTrue(barPrefix + ".directory", true)) {
    if (std::string regex = config.get("exclude", ""); !regex.empty()) {
        excluded.emplace(regex);
    }
    for (const std::string &filter : config.list("filter")) {
        filters.emplace_back("\\b" + lowerCase(filter) + "\\b");
    }
    int64_t from = parseLong(trim(config.get("delay.start", std::to_string(start))));
    int64_t to = parseLong(trim(config.get("delay.end", std::to_string(end))));
    if (from >= 0 && from < to && to <= 86400) {
        startDelay = int(from);
        endDelay = int(to);
    }
}

std::string LookupSettings::withoutFiltered(const std::string &title) const {
    std::string text = lowerCase(title);
    for (const Pattern &filter : filters) {
        text = filter.replaceAll(text, "");
    }
    return text;
}

std::chrono::milliseconds LookupSettings::delay() const {
    thread_local std::mt19937 random{std::random_device()()};
    return std::chrono::milliseconds(std::max(200, 1000 * std::uniform_int_distribution(startDelay, endDelay - 1)(random)));
}

bool isInSection(Master &master, const std::string &directory, const std::vector<std::string> &sections) {
    std::optional<Section> section = master.sections()->of(directory);
    return section && section->path != "/" && std::any_of(sections.begin(), sections.end(), [&](const std::string &name) {
        return equalsIgnoreCase(trim(name), section->name);
    });
}

bool isReleaseName(const std::string &name) {
    static const Pattern RELEASE("(\\w+\\.){3,}\\w+-\\w+");
    return RELEASE.find(name);
}

void addText(plugin::Reply &reply, const std::string &text) {
    for (const std::string &line : split(text, '\n')) {
        reply.add(line);
    }
}

void printText(Call &call, const std::string &text, int code) {
    for (const std::string &line : split(text, '\n')) {
        call.session.printText(std::to_string(code) + "- " + line + "\r\n");
    }
}

std::string wrapped(const std::string &text, size_t width) {
    std::string result;
    size_t used = 0;
    for (const std::string &word : split(text, ' ')) {
        if (!result.empty()) {
            bool fits = used + 1 + word.size() <= width;
            result += fits ? ' ' : '\n';
            used = fits ? used + 1 : 0;
        }
        result += word;
        used += word.size();
    }
    return result;
}

std::string directoryOf(Call &call) {
    if (call.argument.empty()) {
        return call.session.directory();
    }
    Entry entry = call.master.files.get(call.account(), resolvePath(call.session.directory(), call.argument));
    if (!entry.isDirectory()) {
        throw VfsError(VfsError::Invalid, "Not a directory: " + entry.path);
    }
    return entry.path;
}

plugin::File barIn(Master &master, const std::string &directory, const std::string &name, bool isDirectory) {
    plugin::File bar;
    bar.type = isDirectory ? plugin::File::Directory : plugin::File::Regular;
    bar.name = replaced(name, "/", "-");
    bar.path = joinPath(directory, bar.name);
    bar.owner = bar.group = "drftpd";
    bar.modified = master.vfs.get(directory).lastModified;
    return bar;
}

std::string fetch(const std::string &url, const std::string &authorization, int timeoutSeconds) {
    HttpRequest request;
    request.url = url;
    request.authorization = authorization;
    request.followsRedirects = authorization.empty();
    request.connectTimeout = request.responseTimeout = timeoutSeconds * 1000;
    request.maxBody = 8 << 20;
    const std::string host = Url::parse(url).host;
    HttpResponse response;
    try {
        response = HttpClient().request(request);
    } catch (const std::runtime_error &e) {
        // An address may have an API key in it
        std::string message = replaced(e.what(), url, host);
        throw HttpError(message.starts_with(host) ? message : host + ": " + message);
    }
    if (response.status != 200) {
        throw HttpStatusError(host, response.status);
    }
    return response.body;
}

bool RateLimit::allows() {
    std::lock_guard lock(_mutex);
    Clock::time_point now = Clock::now();
    while (!_recent.empty() && _recent.front() <= now - std::chrono::minutes(1)) {
        _recent.pop_front();
    }
    if (_recent.size() >= _perMinute) {
        return false;
    }
    _recent.push_back(now);
    return true;
}

// ---- the queue ----

void LookupQueue::start() {
    _thread = std::thread([this] { run(); });
}

void LookupQueue::stop() {
    {
        std::lock_guard lock(_mutex);
        _stopping = true;
    }
    _wake.notify_all();
    if (_thread.joinable()) {
        _thread.join();
    }
}

void LookupQueue::add(const std::string &task) {
    std::lock_guard lock(_mutex);
    if (_tasks.size() >= MOST) {
        logWarn("Too many releases to look up, " + task + " is left out");
    } else if (std::find(_tasks.begin(), _tasks.end(), task) == _tasks.end()) {
        _tasks.push_back(task);
        _wake.notify_all();
    }
}

size_t LookupQueue::size() const {
    std::lock_guard lock(_mutex);
    return _tasks.size();
}

bool LookupQueue::pause() {
    std::chrono::milliseconds time = _pause();
    std::unique_lock lock(_mutex);
    return !_wake.wait_for(lock, time, [this] { return _stopping; });
}

void LookupQueue::run() {
    do {
        std::string task;
        {
            std::unique_lock lock(_mutex);
            _wake.wait(lock, [this] { return _stopping || !_tasks.empty(); });
            if (_stopping) {
                return;
            }
            task = _tasks.front();
            _tasks.pop_front();
        }
        try {
            _work(task);
        } catch (const std::exception &e) {
            logWarn("Looking up " + task + " failed: " + e.what());
        }
    } while (pause());
}

} // namespace drftpd
