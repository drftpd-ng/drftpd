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

#include <map>
#include <mutex>
#include <string>

/** So that strangers on IRC can not keep the bot busy or try passwords. */
namespace drftpd {

/** Who somebody on IRC is for the limits: the host in lower case, or the /64 network of an IPv6 address. */
std::string limitKey(const std::string &host);

/**
 * So many requests at once and then one per interval, of everybody together and of each one. It remembers only those
 * that used up some of theirs. For one thread.
 */
class RateLimiter {
public:
    using Millis = std::chrono::milliseconds;
    RateLimiter(int burst, Millis interval, int burstOfOne, Millis intervalOfOne)
        : _burst(burst), _burstOfOne(burstOfOne), _interval(interval), _intervalOfOne(intervalOfOne) {}

    bool accept(const std::string &who, Clock::time_point now = Clock::now());
    /** Whether they are over the limit of their own; this does not count as a request, only as refused. */
    bool refuses(const std::string &who, Clock::time_point now = Clock::now());
    /** How many were refused since the last answer; 0 when that is less than a minute ago. */
    int refusedToReport(Clock::time_point now = Clock::now());
    size_t size() const { return _ones.size(); }

private:
    // Each request moves the time forward by an interval: what it is ahead of now is what was used up.
    void forget(Clock::time_point now);
    bool isOverLimitOfOne(const std::string &who, Clock::time_point now);

    const int _burst, _burstOfOne;
    const Millis _interval, _intervalOfOne;
    Clock::time_point _all{};
    std::map<std::string, Clock::time_point> _ones;
    int _refused = 0;
    Clock::time_point _nextReport{};
};

/** For passwords: after three wrong ones there is a pause, which gets longer with each further one. */
class PasswordThrottle {
public:
    static constexpr std::chrono::minutes FIRST_PAUSE{1}, LONGEST_PAUSE{30}, MEMORY{60};
    static constexpr int FREE_FAILURES = 3;
    static constexpr size_t MOST = 4096, REQUESTERS_TO_WARN = 5;

    /** Before the check. It counts as a failure until succeeded(), so that many at the same time do not help. */
    bool reserve(const std::string &who, Clock::time_point now = Clock::now());
    void succeeded(const std::string &who);
    /** True once an hour when so many different ones failed for this account that it is worth a warning. */
    bool failedFor(const std::string &account, const std::string &who, Clock::time_point now = Clock::now());

private:
    struct Failures {
        int count = 0;
        Clock::time_point last, refusedUntil;
    };
    struct Account {
        std::map<std::string, Clock::time_point> requesters;
        Clock::time_point last, nextWarning;
    };
    template<typename Value> static Value &entry(std::map<std::string, Value> &map, const std::string &key,
                                                 Clock::time_point now);
    static Clock::duration pause(int count);

    std::mutex _mutex;
    std::map<std::string, Failures> _failures;
    std::map<std::string, Account> _accounts;
};

} // namespace drftpd
