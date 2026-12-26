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
#include "selection.h"

#include "pattern.h"
#include "text.h"

#include <algorithm>
#include <limits>
#include <random>
#include <set>
#include <utility>

namespace drftpd {

namespace {

using Candidates = std::vector<Candidate>;
using Filter = Selection::Filter;

/** Reads the settings of one filter: "3.multiplier" and so on. */
class Settings {
public:
    Settings(const Properties &p, const std::string &number) : _p(p), _number(number) {}

    std::string key(const std::string &name) const { return _number + "." + name; }
    std::string text(const std::string &name) const { return trim(_p.require(key(name))); }
    std::string text(const std::string &name, const std::string &fallback) const {
        return trim(_p.get(key(name), fallback));
    }
    bool has(const std::string &name) const { return _p.find(key(name)); }
    int64_t size(const std::string &name) const { return size(name, text(name)); }
    int64_t size(const std::string &name, std::string value) const {
        if (value.size() > 2 && value.substr(value.size() - 2) == "/s") {
            value.resize(value.size() - 2);
        }
        try {
            return parseBytes(value);
        } catch (const std::invalid_argument &) {
            throw std::runtime_error(key(name) + " is not a valid size: " + value);
        }
    }
    int64_t number(const std::string &name) const {
        try {
            return parseLong(text(name));
        } catch (const std::invalid_argument &) {
            throw std::runtime_error(key(name) + " is not a number: " + text(name));
        }
    }
    double multiplier(const char *fallback = nullptr) const {
        return parseMultiplier(fallback ? text("multiplier", fallback) : text("multiplier"));
    }
    const Properties &all() const { return _p; }

private:
    const Properties &_p;
    const std::string _number;
};

int64_t speedOf(const Candidate &c, Direction direction) {
    return direction == Direction::Upload ? c.status.uploadSpeed : c.status.downloadSpeed;
}

template<typename Predicate> void removeIf(Candidates &candidates, Predicate predicate) {
    candidates.erase(std::remove_if(candidates.begin(), candidates.end(), predicate), candidates.end());
}

/** "slave1+500 slave2-5 slave3+remove all+1" */
struct Assignment {
    std::string slave; // "all" for every slave
    int64_t score = 0;
    bool remove = false;

    bool isFor(const std::string &name) const { return slave == name || equalsIgnoreCase(slave, "all"); }

    static std::vector<Assignment> parse(const std::string &text) {
        std::vector<Assignment> list;
        std::string spaced = text;
        std::replace(spaced.begin(), spaced.end(), ',', ' ');
        for (const std::string &word : split(spaced, ' ')) {
            if (word.empty()) {
                continue;
            }
            // names may contain a "-": the last sign counts
            size_t sign = word.find_last_of("+-");
            std::string value = sign == std::string::npos ? "" : word.substr(sign + 1);
            Assignment a;
            a.remove = value == "remove";
            if (sign == 0 || value.empty()
                    || (!a.remove && value.find_first_not_of("0123456789") != std::string::npos)) {
                throw std::runtime_error(word + " is not a valid assign slave expression");
            }
            a.slave = word.substr(0, sign);
            a.score = a.remove ? 0 : parseLong(value) * (word[sign] == '-' ? -1 : 1);
            list.push_back(std::move(a));
        }
        return list;
    }
};


Filter bandwidth(const Settings &s) {
    return [multiplier = s.multiplier()](Candidates &all, const SelectionRequest &r) {
        for (Candidate &c : all) {
            c.score -= int64_t(double(speedOf(c, r.direction)) * multiplier);
        }
    };
}

/** One point for the least recently used of those that have the same score. */
Filter cycle(const Settings &) {
    return [](Candidates &all, const SelectionRequest &) {
        std::map<int64_t, Candidate *> leastUsed;
        for (Candidate &c : all) {
            Candidate *&least = leastUsed[c.score];
            if (!least || c.lastTransfer < least->lastTransfer) {
                least = &c;
            }
        }
        for (auto &[score, candidate] : leastUsed) {
            candidate->score++;
        }
    };
}

Filter maxTransfers(const Settings &s) {
    return [max = s.number("maxtransfers")](Candidates &all, const SelectionRequest &r) {
        removeIf(all, [&](const Candidate &c) {
            return (r.direction == Direction::Upload ? c.status.uploads : c.status.downloads) > max;
        });
    };
}

Filter maxTransfersPerSlave(const Settings &s) {
    return [assign = Assignment::parse(s.text("assign")), pattern = Pattern(s.text("match"), true),
            negate = s.text("negate.expression", "false") == "true"](Candidates &all, const SelectionRequest &r) {
        if (negate == pattern.find(r.path)) {
            return;
        }
        removeIf(all, [&](const Candidate &c) {
            return std::any_of(assign.begin(), assign.end(), [&](const Assignment &a) {
                return equalsIgnoreCase(a.slave, c.name) && c.status.uploads + c.status.downloads > a.score;
            });
        });
    };
}

Filter maxBandwidth(const Settings &s) {
    return [max = s.size("maxbandwidth")](Candidates &all, const SelectionRequest &r) {
        removeIf(all, [&](const Candidate &c) { return speedOf(c, r.direction) > max; });
    };
}

Filter minFreeSpace(const Settings &s) {
    return [min = s.size("minfreespace"), multiplier = s.multiplier()](Candidates &all, const SelectionRequest &) {
        if (multiplier == 0) {
            removeIf(all, [&](const Candidate &c) { return c.status.free < min; });
            return;
        }
        for (Candidate &c : all) {
            if (c.status.free < min) {
                c.score -= int64_t(double(min - c.status.free) * multiplier);
            }
        }
    };
}

Filter minTimeOnline(const Settings &s) {
    return [min = parseDuration(s.text("mintime")), multiplier = s.multiplier()](Candidates &all,
                                                                                const SelectionRequest &) {
        int64_t now = nowMillis();
        for (Candidate &c : all) {
            int64_t since = now - c.lastTransfer;
            if (since < min) {
                c.score -= int64_t(double(since) * multiplier);
            }
        }
    };
}

Filter matchDirectory(const Settings &s, bool isRegex) {
    std::string match = s.text("match");
    return [assign = Assignment::parse(s.text("assign")), isRegex,
            pattern = isRegex ? Pattern(match, true) : Pattern::glob(match),
            negate = equalsIgnoreCase(s.text("negate.expression", "false"), "true"),
            removeOthers = equalsIgnoreCase(s.text("assume.remove", "false"), "true")](Candidates &all,
                                                                                    const SelectionRequest &r) {
        if (negate == (isRegex ? pattern.find(r.path) : pattern.matches(r.path))) {
            return;
        }
        for (const Assignment &a : assign) {
            if (a.remove) {
                removeIf(all, [&](const Candidate &c) { return a.isFor(c.name); });
                continue;
            }
            for (Candidate &c : all) {
                c.score += a.isFor(c.name) ? a.score : 0;
            }
        }
        if (removeOthers) {
            removeIf(all, [&](const Candidate &c) {
                return std::none_of(assign.begin(), assign.end(), [&](const Assignment &a) { return a.isFor(c.name); });
            });
        }
    };
}

/** Only the slaves with the lowest number of files in the directory. */
Filter stripeFiles(const Settings &) {
    return [](Candidates &all, const SelectionRequest &) {
        int least = std::numeric_limits<int>::max();
        for (const Candidate &c : all) {
            least = std::min(least, c.filesInDirectory);
        }
        removeIf(all, [&](const Candidate &c) { return c.filesInDirectory > least; });
    };
}

/** Points for the slaves that hold most files of the release. */
Filter slaveTop(const Settings &s) {
    return [top = size_t(std::max<int64_t>(s.number("topslaves"), 0)), points = s.number("assign")](
            Candidates &all, const SelectionRequest &r) {
        if (std::count(r.path.begin(), r.path.end(), '/') < 3) { // not in a directory of a section
            return;
        }
        std::vector<std::pair<int, std::string>> order;
        for (const Candidate &c : all) {
            order.emplace_back(-c.filesInRelease, c.name);
        }
        std::sort(order.begin(), order.end());
        std::set<std::string> best;
        for (size_t i = 0; i < std::min(top, order.size()); i++) {
            best.insert(order[i].second);
        }
        if (points == 0) {
            removeIf(all, [&](const Candidate &c) { return !best.count(c.name); });
        }
        for (Candidate &c : all) {
            c.score += best.count(c.name) ? points : 0;
        }
    };
}

/** A soft and a hard limit for the traffic of a slave in a month. */
Filter monthlyTraffic(const Settings &s, Selection::QuotaListener listener) {
    std::map<std::string, int64_t> limits;
    std::string prefix = s.key("limit.");
    for (const auto &[key, value] : s.all().all()) {
        if (key.compare(0, prefix.size(), prefix) == 0) {
            limits[key.substr(prefix.size())] = s.size("limit", trim(value));
        }
    }
    int64_t limit = s.has("limit") ? s.size("limit") : -1;
    std::string warn = s.text("warn", ""), direction = s.text("direction", "both");
    double percent = 0;
    int64_t warnBytes = -1;
    if (!warn.empty() && warn.back() == '%') {
        char *end = nullptr;
        percent = strtod(warn.c_str(), &end);
        if (end != &warn.back() || percent <= 0 || percent > 100) {
            throw std::runtime_error(s.key("warn") + " must be above 0% and at most 100%: " + warn);
        }
    } else if (!warn.empty()) {
        warnBytes = s.size("warn");
    }
    bool up = !equalsIgnoreCase(direction, "down"), down = !equalsIgnoreCase(direction, "up");
    if (up && down && !equalsIgnoreCase(direction, "both")) {
        throw std::runtime_error(s.key("direction") + " must be up, down or both: " + direction);
    }
    // Not made anew with each reload, so that nothing is told twice
    static std::mutex mutex;
    static std::map<std::string, int> levels;
    auto track = [=](const std::string &slave, int level, int64_t used, int64_t max) {
        std::string key = slave + (up ? "|u" : "|") + (down ? "d|" : "|") + std::to_string(max);
        {
            std::lock_guard lock(mutex);
            if (level <= std::exchange(levels[key], level)) {
                return;
            }
        }
        std::string message = std::string(level == 2 ? "reached" : "is close to") + " its monthly traffic limit: "
                + formatBytes(used) + " of " + formatBytes(max) + " used";
        logInfo("Slave " + slave + " " + message);
        if (listener) {
            listener(slave, level == 2, message);
        }
    };
    return [=, multiplier = s.multiplier("1")](Candidates &all, const SelectionRequest &) {
        removeIf(all, [&](Candidate &c) {
            auto own = limits.find(c.name);
            int64_t max = own != limits.end() ? own->second : limit;
            if (max < 0) {
                return false;
            }
            // "up" is what the slave sends, as in SITE SLAVE
            int64_t used = (up ? c.sentInMonth : 0) + (down ? c.receivedInMonth : 0);
            int64_t soft = percent > 0 ? int64_t(double(max) * percent / 100) : warnBytes < 0 ? max : warnBytes;
            track(c.name, used >= max ? 2 : used >= soft ? 1 : 0, used, max);
            if (used >= max || (used >= soft && multiplier == 0)) {
                return true;
            }
            c.score -= used >= soft ? int64_t(double(used - soft) * multiplier) : 0;
            return false;
        });
    };
}

} // namespace

double parseMultiplier(const std::string &text) {
    if (equalsIgnoreCase(text, "remove")) {
        return 0;
    }
    double result = 1;
    for (size_t pos = 0; pos < text.size();) {
        bool divide = text[pos] == '/';
        pos += divide || text[pos] == '*';
        size_t end = std::min(text.find_first_of("*/", pos), text.size());
        std::string number = trim(text.substr(pos, end - pos));
        char *rest = nullptr;
        double value = strtod(number.c_str(), &rest);
        if (number.empty() || *rest) {
            throw std::runtime_error("Invalid multiplier: " + text);
        }
        result = divide ? result / value : result * value;
        pos = end;
    }
    return result;
}

Selection::Factory Selection::monthlyTraffic(QuotaListener listener) {
    return [listener](const Properties &p, const std::string &number) {
        return drftpd::monthlyTraffic(Settings(p, number), listener);
    };
}

const Selection::Factories &Selection::builtIn() {
    auto make = [](Filter (*f)(const Settings &)) -> Factory {
        return [f](const Properties &p, const std::string &number) { return f(Settings(p, number)); };
    };
    static const Factories all{{"bandwidth", make(bandwidth)}, {"cycle", make(cycle)},
            {"maxtransfers", make(maxTransfers)}, {"maxtransfersperslave", make(maxTransfersPerSlave)},
            {"maxbandwidth", make(maxBandwidth)}, {"minfreespace", make(minFreeSpace)},
            {"mintimeonline", make(minTimeOnline)}, {"stripefiles", make(stripeFiles)},
            {"monthlytraffic", monthlyTraffic(nullptr)}, {"slavetop", make(slaveTop)},
            {"matchdir", make([](const Settings &s) { return matchDirectory(s, false); })},
            {"matchdirex", make([](const Settings &s) { return matchDirectory(s, true); })}};
    return all;
}

Selection::Selection(const Properties &p, const Factories &factories) {
    std::set<int64_t> numbers;
    for (const auto &[key, value] : p.all()) {
        size_t dot = key.find(".filter");
        if (dot != std::string::npos && dot > 0 && dot + 7 == key.size()
                && key.find_first_not_of("0123456789") == dot && dot < 10) {
            numbers.insert(parseLong(key.substr(0, dot)));
        }
    }
    for (int64_t number : numbers) {
        std::string name = trim(p.get(std::to_string(number) + ".filter", ""));
        auto factory = factories.find(name);
        if (factory == factories.end()) {
            throw std::runtime_error("Unknown filter '" + name + "' in " + p.name());
        }
        try {
            _filters.push_back(factory->second(p, std::to_string(number)));
        } catch (const std::exception &e) {
            throw std::runtime_error("Filter " + std::to_string(number) + " in " + p.name() + ": " + e.what());
        }
    }
}

int Selection::best(const std::vector<Candidate> &candidates, const SelectionRequest &request) const {
    Candidates left = candidates;
    for (const Filter &filter : _filters) {
        filter(left, request);
    }
    if (left.empty()) {
        return -1;
    }
    // the highest score, then the least recently used, then by chance
    auto rank = [](const Candidate &c) { return std::pair(-c.score, c.lastTransfer); };
    auto top = rank(*std::min_element(left.begin(), left.end(),
                                      [&](const Candidate &a, const Candidate &b) { return rank(a) < rank(b); }));
    removeIf(left, [&](const Candidate &c) { return rank(c) != top; });
    static thread_local std::mt19937 random{std::random_device{}()};
    const std::string &name = left[std::uniform_int_distribution<size_t>(0, left.size() - 1)(random)].name;
    for (size_t i = 0; i < candidates.size(); i++) {
        if (candidates[i].name == name) {
            return int(i);
        }
    }
    return -1;
}

namespace {

/** What the filters look at, of the slaves that are available. */
Candidates candidatesFrom(const std::vector<SlavePtr> &slaves, const SelectionRequest &request, Vfs &vfs) {
    Candidates candidates;
    for (const SlavePtr &slave : slaves) {
        std::optional<SlaveStatus> status = slave->status();
        if (!status || !slave->isAvailable()) {
            continue;
        }
        Candidate c;
        c.name = slave->name();
        c.status = *status;
        c.lastTransfer = slave->lastTransfer(request.direction);
        c.receivedInMonth = slave->received().bytes[TransferCounts::Month];
        c.sentInMonth = slave->sent().bytes[TransferCounts::Month];
        try {
            std::string directory = parentOf(request.path);
            c.filesInDirectory = vfs.slaveFileCount(directory, c.name);
            while (std::count(directory.begin(), directory.end(), '/') > 2) { // /SECTION/release
                directory = parentOf(directory);
            }
            c.filesInRelease = vfs.slaveFileCount(directory, c.name);
        } catch (const VfsError &) {
        }
        candidates.push_back(std::move(c));
    }
    return candidates;
}

} // namespace

SlavePtr Selection::choose(const std::vector<SlavePtr> &slaves, const SelectionRequest &request, Vfs &vfs) const {
    std::lock_guard lock(_mutex);
    Candidates candidates = candidatesFrom(slaves, request, vfs);
    int index = best(candidates, request);
    if (index < 0) {
        return nullptr;
    }
    SlavePtr slave = *std::find_if(slaves.begin(), slaves.end(), [&](const SlavePtr &s) {
        return s->name() == candidates[size_t(index)].name;
    });
    _lastTime = std::max(nowMillis(), _lastTime + 1);
    slave->setLastTransfer(request.direction, _lastTime);
    return slave;
}

std::vector<Candidate> Selection::rate(const std::vector<SlavePtr> &slaves, const SelectionRequest &request,
                                       Vfs &vfs) const {
    Candidates left = candidatesFrom(slaves, request, vfs);
    for (const Filter &filter : _filters) {
        filter(left, request);
    }
    return left;
}

} // namespace drftpd
