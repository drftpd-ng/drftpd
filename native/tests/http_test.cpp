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
#include "check.h"

#include <atomic>
#include <functional>
#include <poll.h>
#include <mutex>
#include <sys/socket.h>
#include <thread>
#include <vector>

#include "http.h"
#include "net.h"
#include "speedtest.h"

using namespace drftpd;

namespace {

/** Answers each request with what the function makes of it; an answer that starts with "!" also ends the connection. */
class Server {
public:
    using Answer = std::function<std::string(const std::string &request)>;

    explicit Server(Answer answer)
        : _answer(std::move(answer)), _listener(listenInRange(0, 0, 0, Address::parse("127.0.0.1"), _port)),
          _thread([this] { run(); }) {}

    ~Server() {
        _stop = true;
        _thread.join();
        for (std::thread &t : _connections) {
            t.join();
        }
    }

    std::string url(const std::string &path) const { return "http://127.0.0.1:" + std::to_string(_port) + path; }
    int connections() const { return _count; }

private:
    void run() {
        while (!_stop) {
            if (waitFor(_listener.get(), POLLIN, 20)) {
                ++_count;
                _connections.emplace_back([this, fd = acceptOne(_listener.get(), 1000, _stop)] { serve(fd.get()); });
            }
        }
    }

    void serve(int fd) {
        std::string data;
        while (!_stop) {
            const size_t head = data.find("\r\n\r\n");
            const size_t field = data.find("Content-Length: ");
            const size_t body = field < head ? std::stoul(data.substr(field + 16)) : 0;
            if (head != std::string::npos && data.size() >= head + 4 + body) {
                std::string answer = _answer(data.substr(0, head + 4 + body));
                data.erase(0, head + 4 + body);
                const bool last = answer[0] == '!';
                answer.erase(0, last);
                send(fd, answer.data(), answer.size(), MSG_NOSIGNAL);
                if (last) {
                    return;
                }
                continue;
            }
            char buffer[65536];
            if (waitFor(fd, POLLIN, 20)) {
                const ssize_t n = recv(fd, buffer, sizeof buffer, 0);
                if (n == 0 || (n < 0 && errno != EAGAIN)) {
                    return;
                }
                data.append(buffer, size_t(std::max<ssize_t>(n, 0)));
            }
        }
    }

    Answer _answer;
    uint16_t _port = 0;
    Fd _listener;
    std::atomic<bool> _stop{false};
    std::atomic<int> _count{0};
    std::vector<std::thread> _connections;
    std::thread _thread;
};

std::string ok(const std::string &body) {
    return "HTTP/1.1 200 OK\r\nContent-Length: " + std::to_string(body.size()) + "\r\n\r\n" + body;
}

std::string pathOf(const std::string &request) {
    const size_t start = request.find(' ') + 1;
    return request.substr(start, request.find(' ', start) - start);
}

void testUrls() {
    const Url url = Url::parse("HTTP://example.org:8080/a/b.php?x=1#y");
    CHECK_EQUAL(url.host, std::string("example.org"));
    CHECK_EQUAL(url.port, uint16_t(8080));
    CHECK_EQUAL(url.target, std::string("/a/b.php?x=1"));
    CHECK_EQUAL(url.authority(), std::string("example.org:8080"));
    CHECK_EQUAL(Url::parse("https://[2001:db8::1]").host, std::string("2001:db8::1"));
    CHECK_EQUAL(Url::parse("https://[2001:db8::1]:443/").authority(), std::string("[2001:db8::1]"));
    CHECK_EQUAL(Url::parse("http://h?q").target, std::string("/?q"));
    for (const char *bad : {"", "example.org", "ftp://h/", "http://", "http://h:0/", "http://h:x/", "http://h/a b",
                            "http://h/\r\nX: y", "http://user@h/", "http://[::1/"}) {
        CHECK_THROWS(Url::parse(bad), HttpError);
    }
    auto target = [&](const char *reference) { return url.resolve(reference).target; };
    CHECK_EQUAL(target("c"), std::string("/a/c"));
    CHECK_EQUAL(target("../c/./d/"), std::string("/c/d/"));
    CHECK_EQUAL(target("/../../c/.."), std::string("/"));
    CHECK_EQUAL(target("?z=/../w"), std::string("/a/b.php?z=/../w"));
    CHECK_EQUAL(target("#z"), std::string("/a/b.php?x=1"));
    CHECK_EQUAL(url.resolve("//other/c").host, std::string("other"));
    CHECK(url.resolve("https://other/c").secure);
    CHECK(url.resolve("/go?to=http://other/").sameServer(url));
    CHECK_EQUAL(formEncode("aZ0-_.* +&\xC3\xBC"), std::string("aZ0-_.*+%2B%26%C3%BC"));
}

void testClient() {
    std::atomic<int> requests{0};
    const Server server([&](const std::string &request) -> std::string {
        const std::string path = pathOf(request);
        ++requests;
        if (path == "/chunked") {
            return "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5;x=1\r\nhello\r\nA\r\n, 10 bytes\r\n0\r\nT: 1\r\n\r\n";
        }
        if (path == "/continue") {
            return "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 204 No Content\r\n\r\n";
        }
        if (path == "/end") {
            return "!HTTP/1.0 200 OK\r\n\r\nup to the end";
        }
        if (path == "/cut") {
            return "!HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nshort";
        }
        if (path == "/leave") { // the connection ends although the answer does not say so
            return "!" + ok("bye");
        }
        if (path == "/headers") {
            return "HTTP/1.1 200 OK\r\nX: " + std::string(70000, 'x') + "\r\n\r\n";
        }
        if (path == "/smtp") {
            return "220 hello\r\n";
        }
        if (path == "/negative") {
            return "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n";
        }
        if (path == "/found" || path == "/temporary" || path == "/loop") {
            return std::string("HTTP/1.1 ") + (path == "/temporary" ? "307 x" : "302 x") + "\r\nLocation: "
                    + (path == "/loop" ? "loop" : "echo") + "\r\nContent-Length: 0\r\n\r\n";
        }
        if (path == "/silent") {
            return "HTTP/1.1 200 OK\r\n";
        }
        return ok(request);
    });
    HttpClient client;
    HttpRequest request;
    request.responseTimeout = 200;
    auto get = [&](const std::string &path) {
        request.url = server.url(path);
        return client.request(request);
    };
    CHECK_EQUAL(get("/echo?a").body.substr(0, 27), std::string("GET /echo?a HTTP/1.1\r\nHost:"));
    CHECK_EQUAL(get("/chunked").body, std::string("hello, 10 bytes"));
    CHECK_EQUAL(get("/continue").status, 204);
    CHECK_EQUAL(get("/found").body.substr(0, 9), std::string("GET /echo"));
    CHECK_EQUAL(server.connections(), 1);
    CHECK_EQUAL(get("/end").body, std::string("up to the end"));
    CHECK_EQUAL(get("/leave").body, std::string("bye"));
    CHECK_EQUAL(get("/echo").status, 200);
    CHECK_EQUAL(server.connections(), 3);
    for (const char *bad : {"/cut", "/headers", "/smtp", "/negative", "/silent"}) {
        CHECK_THROWS(get(bad), HttpError);
        CHECK_EQUAL(get("/echo").status, 200); // nothing of the bad answer is left over
    }
    requests = 0;
    CHECK_THROWS(get("/loop"), HttpError);
    CHECK_EQUAL(int(requests), 11);

    request.form = "a=b";
    const std::string posted = get("/temporary").body;
    CHECK_EQUAL(posted.substr(0, 10), std::string("POST /echo"));
    CHECK_EQUAL(posted.substr(posted.size() - 7), std::string("\r\n\r\na=b"));
    CHECK_EQUAL(get("/found").body.substr(0, 9), std::string("GET /echo"));
    request.form = std::nullopt;
    request.maxBody = 10;
    CHECK_THROWS(get("/chunked"), HttpError);
    CHECK_THROWS(get("/echo"), HttpError);
    request.maxBody = 15;
    request.keepBody = false;
    const HttpResponse counted = get("/chunked");
    CHECK_EQUAL(counted.length, int64_t(15));
    CHECK_EQUAL(counted.body, std::string());

    request.url = "http://127.0.0.1:1/";
    CHECK_THROWS(client.request(request), NetError);
}

void testSpeedTest() {
    std::mutex mutex;
    size_t largest = 0;
    const Server server([&](const std::string &request) {
        const std::string path = pathOf(request);
        const size_t body = request.size() - request.find("\r\n\r\n") - 4;
        if (path == "/a/latency.txt" || path == "/b/latency.txt") {
            std::this_thread::sleep_for(std::chrono::milliseconds(path[1] == 'b' ? 20 : 0));
            return ok("test=test\n");
        }
        if (path == "/a/random10x10.jpg") {
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
            return ok(std::string(5000, 'j'));
        }
        if (path != "/a/upload.php") {
            return std::string("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
        const std::lock_guard lock(mutex);
        largest = std::max(largest, body);
        return body > 2100 ? std::string("HTTP/1.1 413 Too Large\r\nContent-Length: 0\r\n\r\n")
                : ok("size=" + std::to_string(body));
    });
    Properties p = Properties::parse("sizes=10,x\nsize.loop=2\nmax.down.time=1\nmax.up.time=0\npayload.repeat=100\n"
            "payload.string=0123456789\nthreads.up=2\nthreads.down=99\n");
    const SpeedTestResult result = SpeedTest(p).run({server.url("/none/upload.php"), server.url("/b/upload.php"),
            server.url("/a/upload.php")});
    CHECK_EQUAL(result.url.value_or(""), server.url("/a/upload.php"));
    CHECK(result.latency < 20);
    CHECK(result.down > 0 && result.down < 12.1); // 3 x 5000 bytes in 10 ms or more
    CHECK_EQUAL(result.up, 0.0f); // no time for it
    CHECK_EQUAL(largest, size_t(0));

    p.set("max.up.time", "1");
    p.set("payload.loop", "3");
    CHECK(SpeedTest(p).run({server.url("/a/upload.php")}).up > 0);
    CHECK_EQUAL(largest, size_t(3009)); // refused once, then never again as large

    const SpeedTestResult half = SpeedTest(p).run({server.url("/b/upload.php")});
    CHECK_EQUAL(half.url.value_or(""), server.url("/b/upload.php"));
    CHECK_EQUAL(half.down + half.up, 0.0f);
    const SpeedTestResult none = SpeedTest(p).run({"nonsense", server.url("/none/upload.php")});
    CHECK(!none.url);
    CHECK_EQUAL(none.latency, 2147483647);
}

} // namespace

void testHttp() {
    testUrls();
    testClient();
    testSpeedTest();
}
