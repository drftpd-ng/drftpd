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
#include "limits.h"

#include "net.h"

#include <algorithm>
#include <utility>

namespace drftpd {

std::string limitKey(const std::string &host) {
    std::optional<Address> address = Address::parse(host);
    if (!address || !address->isV6()) {
        return lowerCase(host);
    }
    std::vector<std::string> groups = split(address->longText(), ':');
    groups.resize(4);
    return join(groups, ":") + "::/64";
}

// ---- requests ----

void RateLimiter::forget(Clock::time_point now) {
    std::erase_if(_ones, [&](const auto &one) { return one.second <= now; });
}

bool RateLimiter::isOverLimitOfOne(const std::string &who, Clock::time_point now) {
    auto one = _ones.find(who);
    return one != _ones.end() && one->second > now + (_burstOfOne - 1) * _intervalOfOne;
}

bool RateLimiter::accept(const std::string &who, Clock::time_point now) {
    forget(now);
    if (isOverLimitOfOne(who, now) || _all > now + (_burst - 1) * _interval) {
        _refused++;
        return false;
    }
    _all = std::max(_all, now) + _interval;
    auto [one, isNew] = _ones.try_emplace(who, now);
    one->second += _intervalOfOne;
    return true;
}

bool RateLimiter::refuses(const std::string &who, Clock::time_point now) {
    forget(now);
    bool refused = isOverLimitOfOne(who, now);
    _refused += refused;
    return refused;
}

int RateLimiter::refusedToReport(Clock::time_point now) {
    if (!_refused || now < _nextReport) {
        return 0;
    }
    _nextReport = now + std::chrono::minutes(1);
    return std::exchange(_refused, 0);
}

// ---- passwords ----

/** The oldest one goes when there are too many. */
template<typename Value>
Value &PasswordThrottle::entry(std::map<std::string, Value> &map, const std::string &key, Clock::time_point now) {
    std::erase_if(map, [&](const auto &item) { return now - item.second.last > MEMORY; });
    if (map.size() >= MOST && !map.count(key)) {
        map.erase(std::min_element(map.begin(), map.end(), [](const auto &a, const auto &b) {
            return a.second.last < b.second.last;
        }));
    }
    Value &value = map[key];
    value.last = now;
    return value;
}

Clock::duration PasswordThrottle::pause(int count) {
    return std::min<Clock::duration>(FIRST_PAUSE * (1 << std::min(count - FREE_FAILURES, 10)), LONGEST_PAUSE);
}

bool PasswordThrottle::reserve(const std::string &who, Clock::time_point now) {
    std::lock_guard lock(_mutex);
    if (auto known = _failures.find(who); known != _failures.end() && now < known->second.refusedUntil) {
        return false;
    }
    Failures &failures = entry(_failures, who, now);
    if (++failures.count >= FREE_FAILURES) {
        failures.refusedUntil = now + pause(failures.count);
    }
    return true;
}

void PasswordThrottle::succeeded(const std::string &who) {
    std::lock_guard lock(_mutex);
    auto known = _failures.find(who);
    if (known == _failures.end()) {
        return;
    }
    Failures &failures = known->second;
    failures.count = std::max(0, failures.count - 1);
    failures.refusedUntil = failures.count >= FREE_FAILURES ? failures.last + pause(failures.count)
                                                            : Clock::time_point{};
}

bool PasswordThrottle::failedFor(const std::string &name, const std::string &who, Clock::time_point now) {
    std::lock_guard lock(_mutex);
    Account &account = entry(_accounts, name, now);
    std::erase_if(account.requesters, [&](const auto &one) { return now - one.second > MEMORY; });
    if (account.requesters.size() < MOST) {
        account.requesters[who] = now;
    }
    if (account.requesters.size() < REQUESTERS_TO_WARN || now < account.nextWarning) {
        return false;
    }
    account.nextWarning = now + MEMORY;
    return true;
}

} // namespace drftpd
