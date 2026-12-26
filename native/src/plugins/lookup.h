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

#include "util.h"

#include "drftpd/plugin.h"
#include "master.h"
#include "pattern.h"

#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <mutex>
#include <optional>
#include <thread>

/** What the plugins have in common that look up releases on the web: imdb and tvmaze. */
namespace drftpd {

/** The settings that both .conf files have. */
struct LookupSettings {
    /** The delays are in seconds, for when the configuration has none or wrong ones. */
    LookupSettings(const Properties &config, const std::string &barPrefix, int startDelay, int endDelay);

    std::vector<std::string> raceSections, sdSections, hdSections;
    bool searchesReleases;
    std::optional<Pattern> excluded;
    std::vector<Pattern> filters; // words that are no part of a title, in lower case
    int startDelay, endDelay;
    bool hasBar, barIsDirectory;

    /** In lower case, without the filtered words. */
    std::string withoutFiltered(const std::string &title) const;
    bool isExcluded(const std::string &name) const { return excluded && excluded->matches(name); }
    std::chrono::milliseconds delay() const; // a random one
};

/** Whether the directory is in one of the sections. */
bool isInSection(Master &master, const std::string &directory, const std::vector<std::string> &sections);
/** Whether a name looks like Some.Name.With.Dots-GRP. */
bool isReleaseName(const std::string &name);
/** With \n in the text there are more lines. */
void addText(plugin::Reply &reply, const std::string &text);
void printText(Call &call, const std::string &text, int code = 200);
/** With \n after at most so many characters, between words. */
std::string wrapped(const std::string &text, size_t width);
/** The directory of the argument, else the current one; throws VfsError. */
std::string directoryOf(Call &call);
/** The entry for a listing. */
plugin::File barIn(Master &master, const std::string &directory, const std::string &name, bool isDirectory);

struct HttpStatusError : std::runtime_error {
    HttpStatusError(const std::string &host, int status)
            : std::runtime_error(host + ": HTTP " + std::to_string(status)), status(status) {}
    int status;
};
/** The body of an answer 200 to GET; throws std::runtime_error, whose text does not have the address. */
std::string fetch(const std::string &url, const std::string &authorization = "", int timeoutSeconds = 5);

/** Remembers answers for a while. */
template <typename T>
class ExpiringCache {
public:
    ExpiringCache(int64_t hitMillis, int64_t missMillis) : _hitMillis(hitMillis), _missMillis(missMillis) {}

    /** Whether something is known; it may be that there is nothing. */
    bool get(const std::string &key, std::optional<T> &value) {
        std::lock_guard lock(_mutex);
        auto entry = _entries.find(key);
        if (entry == _entries.end() || entry->second.expires <= nowMillis()) {
            return false;
        }
        value = entry->second.value;
        return true;
    }

    void put(const std::string &key, std::optional<T> value) {
        int64_t now = nowMillis(), millis = value ? _hitMillis : _missMillis;
        std::lock_guard lock(_mutex);
        if (_entries.size() >= MOST) {
            std::erase_if(_entries, [now](const auto &entry) { return entry.second.expires <= now; });
        }
        if (_entries.size() >= MOST) {
            _entries.erase(_entries.begin());
        }
        if (millis > 0) {
            _entries.insert_or_assign(key, Entry{std::move(value), now + millis});
        }
    }

private:
    static constexpr size_t MOST = 10000;
    struct Entry {
        std::optional<T> value;
        int64_t expires;
    };
    const int64_t _hitMillis, _missMillis;
    std::mutex _mutex;
    std::map<std::string, Entry> _entries;
};

/** At most so many a minute. */
class RateLimit {
public:
    explicit RateLimit(int perMinute) : _perMinute(size_t(perMinute)) {}
    bool allows();

private:
    const size_t _perMinute;
    std::mutex _mutex;
    std::deque<Clock::time_point> _recent;
};

/** Does one task after the other in a thread, with a pause after each. A task that waits already is not added again. */
class LookupQueue {
public:
    using Work = std::function<void(const std::string &task)>;
    using Pause = std::function<std::chrono::milliseconds()>;
    static constexpr size_t MOST = 1000;

    LookupQueue(Work work, Pause pause) : _work(std::move(work)), _pause(std::move(pause)) {}
    ~LookupQueue() { stop(); }

    void start();
    void stop();
    void add(const std::string &task);
    size_t size() const;
    /** Waits as after a task; false when the queue was stopped. */
    bool pause();

private:
    void run();

    const Work _work;
    const Pause _pause;
    mutable std::mutex _mutex;
    std::condition_variable _wake;
    std::deque<std::string> _tasks;
    bool _stopping = false;
    std::thread _thread;
};

} // namespace drftpd
