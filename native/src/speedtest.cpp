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
#include "speedtest.h"

#include "http.h"

#include <algorithm>
#include <functional>
#include <future>
#include <limits>

namespace drftpd {

namespace {

int number(const Properties &p, const std::string &key, int fallback, int min, int max) {
    const std::string *text = p.find(key);
    if (!text) {
        return fallback;
    }
    try {
        const int64_t value = parseLong(trim(*text));
        if (value >= min && value <= max) {
            return int(value);
        }
    } catch (const std::invalid_argument &) {
    }
    logWarn("Invalid " + key + "=" + *text + " in speedtest.net.slave.conf, using " + std::to_string(fallback));
    return fallback;
}

double secondsSince(Clock::time_point start) {
    return std::chrono::duration<double>(Clock::now() - start).count();
}

/** The address of a file next to the upload script of the server. */
std::string siblingOf(const std::string &server, const std::string &name) {
    return server.substr(0, server.rfind('/') + 1) + name;
}

struct PayloadTooLarge : HttpError {
    PayloadTooLarge() : HttpError("the server refused the size of the upload") {}
};

} // namespace

SpeedTest::SpeedTest(const Properties &p)
    : _sizeLoop(number(p, "size.loop", 4, 1, 1000)), _downThreads(number(p, "threads.down", 3, 1, 64)),
      _upThreads(number(p, "threads.up", 3, 1, 64)), _payloadLoop(number(p, "payload.loop", 20, 1, 1000)),
      _downTime(number(p, "max.down.time", 10, 0, 3600)), _upTime(number(p, "max.up.time", 5, 0, 3600)) {
    const std::string sizes = p.get("sizes", "350,500,750,1000,1500,2000,2500,3000,3500,4000");
    for (const std::string &size : split(sizes, ',')) {
        try {
            _sizes.push_back(int(parseLong(trim(size))));
        } catch (const std::invalid_argument &) {
            logWarn("Invalid size in speedtest.net.slave.conf: " + size);
        }
    }
    const std::string text = formEncode(p.get("payload.string", "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"));
    const int repeat = number(p, "payload.repeat", 7000, 1, 1000000);
    for (int i = 0; i < repeat && _payload.size() < 64 << 20; ++i) {
        _payload += text;
    }
}

SpeedTestResult SpeedTest::run(const std::vector<std::string> &servers) const {
    SpeedTestResult result;
    result.latency = std::numeric_limits<int32_t>::max();
    for (const std::string &server : servers) {
        const int32_t time = latency(server);
        if (time < result.latency) {
            result.latency = time;
            result.url = server;
        }
    }
    if (!result.url) {
        logWarn("Speed test: none of the servers answered");
        return result;
    }
    try {
        result.down = download(*result.url);
    } catch (const std::exception &e) {
        logWarn("The download test with " + *result.url + " failed: " + e.what());
    }
    try {
        result.up = upload(*result.url);
    } catch (const std::exception &e) {
        logWarn("The upload test with " + *result.url + " failed: " + e.what());
    }
    return result;
}

/** The best of three requests over one connection. */
int32_t SpeedTest::latency(const std::string &server) {
    int32_t best = std::numeric_limits<int32_t>::max();
    HttpRequest request;
    request.url = siblingOf(server, "latency.txt");
    request.responseTimeout = 5000;
    HttpClient client;
    try {
        for (int i = 0; i < 3; ++i) {
            const auto start = Clock::now();
            const HttpResponse response = client.request(request);
            if (response.status != 200 || response.body.rfind("test=test", 0) != 0) {
                throw HttpError("unexpected answer, status " + std::to_string(response.status));
            }
            best = std::min(best, int32_t(secondsSince(start) * 1000));
        }
    } catch (const std::exception &e) {
        logWarn("Latency test with " + request.url + ": " + e.what());
    }
    return best;
}

/** Runs the same request several times at once, each with a connection of its own; the time is the average. */
static std::pair<int64_t, double> inParallel(int count, const std::function<int64_t()> &transfer) {
    std::vector<std::future<std::pair<int64_t, double>>> running;
    for (int i = 0; i < count; ++i) {
        running.push_back(std::async(std::launch::async, [&] {
            const auto start = Clock::now();
            const int64_t bytes = transfer();
            return std::pair(bytes, secondsSince(start));
        }));
    }
    std::pair<int64_t, double> sum;
    for (auto &r : running) {
        const auto [bytes, seconds] = r.get();
        sum.first += bytes;
        sum.second += seconds / count;
    }
    return sum;
}

float SpeedTest::download(const std::string &server) const {
    Amount total;
    for (const int size : _sizes) {
        const auto start = Clock::now();
        HttpRequest request;
        const std::string side = std::to_string(size);
        request.url = siblingOf(server, "random" + side + "x" + side + ".jpg");
        request.maxBody = std::numeric_limits<int64_t>::max();
        request.keepBody = false;
        for (int i = 0; i < _sizeLoop && Clock::now() - start <= _downTime; ++i) {
            const auto [bytes, seconds] = inParallel(_downThreads, [&] {
                const HttpResponse response = HttpClient().request(request);
                if (response.status != 200) {
                    throw HttpError("status " + std::to_string(response.status) + " for " + request.url);
                }
                return response.length;
            });
            total.bytes += bytes;
            total.seconds += seconds;
        }
    }
    return total.megabits();
}

float SpeedTest::upload(const std::string &server) const {
    Amount total;
    HttpRequest request;
    request.url = server;
    request.form = "content1=" + _payload;
    const auto start = Clock::now();
    auto timeLeft = [&] { return Clock::now() - start <= _upTime; };
    const size_t step = _payload.size();
    for (bool grow = true; timeLeft();) {
        try {
            for (int i = 0; i < _payloadLoop && (i == 0 || timeLeft()); ++i) {
                const auto [bytes, seconds] = inParallel(_upThreads, [&] {
                    const HttpResponse response = HttpClient().request(request);
                    if (response.status == 413) {
                        throw PayloadTooLarge();
                    }
                    if (response.status != 200 || response.body.rfind("size=", 0) != 0) {
                        throw HttpError("unexpected answer, status " + std::to_string(response.status));
                    }
                    std::string digits; // how many bytes the server received
                    std::copy_if(response.body.begin(), response.body.end(), std::back_inserter(digits),
                            [](char c) { return c >= '0' && c <= '9'; });
                    return parseLong(digits);
                });
                total.bytes += bytes;
                total.seconds += seconds;
            }
        } catch (const PayloadTooLarge &) {
            if (request.form->size() < 2 * step) {
                throw; // also the smallest one
            }
            request.form->resize(request.form->size() - step);
            grow = false;
        }
        if (grow) {
            *request.form += _payload;
        }
    }
    return total.megabits();
}

std::optional<std::string> SpeedTest::nearestServers(int64_t limit) {
    HttpRequest request;
    request.url = "https://www.speedtest.net/api/js/servers?engine=js&limit="
            + std::to_string(std::clamp<int64_t>(limit, 1, 50));
    request.accept = "application/json";
    request.responseTimeout = 10000;
    request.maxBody = 1000000;
    try {
        HttpResponse response = HttpClient().request(request);
        if (response.status == 200) {
            return std::move(response.body);
        }
        logWarn("Status " + std::to_string(response.status) + " for the speedtest.net servers from " + request.url);
    } catch (const std::exception &e) {
        logWarn("Failed fetching speedtest.net servers from " + request.url + ": " + e.what());
    }
    return std::nullopt;
}

} // namespace drftpd
