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
#include "http.h"

#include "net.h"
#include "util.h"

#include <algorithm>
#include <array>
#include <vector>

namespace drftpd {

namespace {

constexpr size_t MAX_HEAD = 64 << 10;
constexpr int MAX_REDIRECTS = 10;
const std::atomic<bool> NEVER{false};

class Deadline {
public:
    explicit Deadline(int millis) : _end(Clock::now() + std::chrono::milliseconds(millis)) {}

    int millisLeft(const std::string &action) const {
        const auto left = std::chrono::ceil<std::chrono::milliseconds>(_end - Clock::now()).count();
        if (left <= 0) {
            throw HttpError("Timed out while " + action);
        }
        return int(left);
    }

private:
    Clock::time_point _end;
};

/** Resolves the "." and ".." parts of a path that starts with a slash. */
std::string withoutDots(const std::string &path) {
    std::vector<std::string> parts;
    const std::vector<std::string> all = split(path.substr(1), '/');
    for (size_t i = 0; i < all.size(); ++i) {
        const bool up = all[i] == "..";
        if (up && !parts.empty()) {
            parts.pop_back();
        }
        if (!up && all[i] != ".") {
            parts.push_back(all[i]);
        } else if (i + 1 == all.size()) {
            parts.emplace_back(); // a directory
        }
    }
    std::string out;
    for (const std::string &part : parts) {
        out += "/" + part;
    }
    return out.empty() ? "/" : out;
}

} // namespace

// ---- addresses ----

Url Url::parse(const std::string &text) {
    if (std::any_of(text.begin(), text.end(), [](char c) { return uint8_t(c) <= ' ' || c == 0x7f; })) {
        throw HttpError("Invalid address: " + text);
    }
    Url url;
    const size_t scheme = text.find("://");
    const std::string name = text.substr(0, scheme);
    url.secure = equalsIgnoreCase(name, "https");
    if (scheme == std::string::npos || (!url.secure && !equalsIgnoreCase(name, "http"))) {
        throw HttpError("Not an http or https address: " + text);
    }
    std::string rest = text.substr(scheme + 3);
    rest = rest.substr(0, rest.find('#'));
    const size_t end = rest.find_first_of("/?");
    std::string server = rest.substr(0, end);
    url.target = end == std::string::npos ? "/" : rest.substr(end);
    if (url.target[0] == '?') {
        url.target.insert(0, "/");
    }
    url.port = url.secure ? 443 : 80;
    const size_t colon = server.find(':', server[0] == '[' ? server.find(']') : 0);
    if (colon != std::string::npos && colon + 1 < server.size()) {
        int64_t port = 0;
        try {
            port = parseLong(server.substr(colon + 1));
        } catch (const std::invalid_argument &) {
        }
        if (port < 1 || port > 65535) {
            throw HttpError("Invalid port in " + text);
        }
        url.port = uint16_t(port);
    }
    server = server.substr(0, colon);
    if (server.size() > 2 && server.front() == '[' && server.back() == ']') {
        server = server.substr(1, server.size() - 2);
    }
    if (server.empty() || server.find_first_of("@[]") != std::string::npos) {
        throw HttpError("Invalid host in " + text);
    }
    url.host = server;
    return url;
}

std::string Url::authority() const {
    const std::string name = host.find(':') == std::string::npos ? host : "[" + host + "]";
    return port == (secure ? 443 : 80) ? name : name + ":" + std::to_string(port);
}

Url Url::resolve(const std::string &reference) const {
    const std::string scheme = secure ? "https:" : "http:";
    if (reference.find("://") < reference.find_first_of("/?#")) {
        return parse(reference);
    }
    if (reference.rfind("//", 0) == 0) {
        return parse(scheme + reference);
    }
    const std::string path = target.substr(0, target.find('?'));
    std::string to = reference;
    if (reference.empty() || reference[0] == '#') {
        to = target;
    } else if (reference[0] == '?') {
        to = path + reference;
    } else if (reference[0] != '/') {
        to = path.substr(0, path.rfind('/') + 1) + reference;
    }
    to = to.substr(0, to.find('#'));
    const size_t query = std::min(to.find('?'), to.size());
    return parse(scheme + "//" + authority() + withoutDots(to.substr(0, query)) + to.substr(query));
}

std::string formEncode(std::string_view value) {
    static const char *HEX = "0123456789ABCDEF";
    std::string out;
    for (const char c : value) {
        if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '-' || c == '_'
                || c == '.' || c == '*') {
            out += c;
        } else if (c == ' ') {
            out += '+';
        } else {
            out += {'%', HEX[uint8_t(c) >> 4], HEX[uint8_t(c) & 15]};
        }
    }
    return out;
}

// ---- one connection ----

struct HttpClient::Connection {
    Connection(const Url &url, int connectTimeout) : server(url) {
        const std::vector<Address> addresses = Address::resolveAll(url.host);
        for (size_t i = 0; !stream; ++i) {
            try {
                Fd fd = connectTo(addresses[i], url.port, std::nullopt, 0, connectTimeout, NEVER);
                stream = std::make_unique<DataStream>(std::move(fd),
                        url.secure ? TlsContext::forWebServer(url.host) : nullptr, true, NEVER);
            } catch (const NetError &) {
                if (i + 1 == addresses.size()) {
                    throw;
                }
            }
        }
        stream->handshake(connectTimeout);
    }

    void send(std::string_view data, int timeout) {
        while (!data.empty()) {
            size_t n = 0;
            for (const Deadline end(timeout); n == 0;) {
                n = stream->write(data.data(), data.size(), end.millisLeft("sending to " + server.host));
            }
            data.remove_prefix(n);
        }
    }

    /** Waits for more data; false at the end of the stream. */
    bool fill(int timeout) {
        long n = -1; // TLS also has messages without data, after which nothing may be there yet
        for (const Deadline end(timeout); n < 0;) {
            n = stream->read(buffer.data(), buffer.size(), end.millisLeft("waiting for " + server.host));
        }
        ready = std::string_view(buffer.data(), size_t(n));
        return n > 0;
    }

    std::string line(int timeout, size_t &budget) {
        std::string text;
        for (;;) {
            if (ready.empty() && !fill(timeout)) {
                throw HttpError(server.host + " closed the connection");
            }
            const size_t end = ready.find('\n');
            const std::string_view part = ready.substr(0, end);
            if (part.size() >= budget) {
                throw HttpError("The answer of " + server.host + " has too long headers");
            }
            budget -= part.size() + 1;
            text += part;
            ready.remove_prefix(part.size() + (end != std::string_view::npos));
            if (end != std::string_view::npos) {
                if (!text.empty() && text.back() == '\r') {
                    text.pop_back();
                }
                return text;
            }
        }
    }

    /** Reads length bytes of the body, or up to the end of the stream for a negative length. */
    void body(int64_t length, const HttpRequest &request, HttpResponse &response) {
        if (length > request.maxBody - response.length) {
            throw HttpError("The answer of " + server.host + " is too long");
        }
        while (length != 0) {
            if (ready.empty() && !fill(request.responseTimeout)) {
                if (length < 0) {
                    return;
                }
                throw HttpError(server.host + " closed the connection before the end of its answer");
            }
            const std::string_view part = ready.substr(0, length < 0 ? std::string_view::npos : size_t(length));
            response.length += int64_t(part.size());
            if (response.length > request.maxBody) {
                throw HttpError("The answer of " + server.host + " is too long");
            }
            if (request.keepBody) {
                response.body += part;
            }
            length -= length < 0 ? 0 : int64_t(part.size());
            ready.remove_prefix(part.size());
        }
    }

    const Url server;
    std::unique_ptr<DataStream> stream;
    std::array<char, 65536> buffer;
    std::string_view ready; // the part of the buffer that nobody has read yet
    bool used = false;      // for a request before this one
};

// ---- requests ----

HttpClient::HttpClient() = default;
HttpClient::~HttpClient() = default;

static int64_t parseLength(const std::string &text, int base) {
    size_t end = 0;
    int64_t length = -1;
    if (!text.empty() && isxdigit(uint8_t(text[0]))) {
        try {
            length = std::stoll(text, &end, base);
        } catch (const std::exception &) {
        }
    }
    if (length < 0 || end != text.size()) {
        throw HttpError("Invalid length in an HTTP answer: " + text);
    }
    return length;
}

HttpResponse HttpClient::exchange(const Url &url, const HttpRequest &request, bool post, std::string &location) {
    std::string head = (post ? "POST " : "GET ") + url.target + " HTTP/1.1\r\nHost: " + url.authority()
            + "\r\nUser-Agent: DrFTPD\r\nAccept: " + request.accept + "\r\n";
    if (!request.authorization.empty()) {
        head += "Authorization: " + request.authorization + "\r\n";
    }
    if (post) {
        head += "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: "
                + std::to_string(request.form->size()) + "\r\n";
    }
    head += "\r\n";

    if (_connection && !_connection->server.sameServer(url)) {
        _connection.reset();
    }
    size_t budget = MAX_HEAD;
    std::string status;
    for (;;) {
        if (!_connection) {
            _connection = std::make_unique<Connection>(url, request.connectTimeout);
        }
        try {
            _connection->send(head, request.responseTimeout);
            if (post) {
                try {
                    _connection->send(*request.form, request.responseTimeout);
                } catch (const NetError &e) { // the server may have refused it already, and says why
                    logDebug("Sending to " + url.host + " ended early: " + e.what());
                }
            }
            status = _connection->line(request.responseTimeout, budget);
            break;
        } catch (const std::exception &) {
            const bool stale = _connection->used && !post; // the server closed it since the last request
            _connection.reset();
            if (!stale) {
                throw;
            }
        }
    }
    // From here on the connection is only kept when everything was read
    std::unique_ptr<Connection> connection = std::move(_connection);
    HttpResponse response;
    bool keep, chunked;
    int64_t length;
    for (;;) {
        if (status.rfind("HTTP/1.", 0) != 0 || status.size() < 12) {
            throw HttpError(url.host + " did not answer with HTTP: " + status.substr(0, 80));
        }
        response.status = int(parseLength(status.substr(9, 3), 10));
        keep = status[7] != '0';
        chunked = false;
        length = -1;
        for (std::string line; !(line = connection->line(request.responseTimeout, budget)).empty();) {
            const size_t colon = line.find(':');
            const std::string name = line.substr(0, colon);
            const std::string value = colon == std::string::npos ? "" : trim(line.substr(colon + 1));
            if (equalsIgnoreCase(name, "Content-Length")) {
                length = parseLength(value, 10);
            } else if (equalsIgnoreCase(name, "Transfer-Encoding")) {
                chunked = equalsIgnoreCase(value, "chunked");
            } else if (equalsIgnoreCase(name, "Connection")) {
                keep = equalsIgnoreCase(value, "keep-alive") || (keep && !equalsIgnoreCase(value, "close"));
            } else if (equalsIgnoreCase(name, "Location")) {
                location = value;
            }
        }
        if (response.status >= 200) {
            break;
        }
        status = connection->line(request.responseTimeout, budget); // 100 Continue and the like
    }
    if (response.status == 204 || response.status == 304) {
        length = 0;
    } else if (chunked) {
        for (;;) {
            size_t chunkBudget = 1024;
            std::string size = connection->line(request.responseTimeout, chunkBudget);
            const int64_t chunk = parseLength(trim(size.substr(0, size.find(';'))), 16);
            if (chunk == 0) {
                break;
            }
            connection->body(chunk, request, response);
            connection->line(request.responseTimeout, chunkBudget);
        }
        while (!connection->line(request.responseTimeout, budget).empty()) {
        }
        length = 0;
    }
    connection->body(length, request, response);
    if (keep && length >= 0) {
        connection->used = true;
        _connection = std::move(connection);
    }
    return response;
}

HttpResponse HttpClient::request(const HttpRequest &request) {
    Url url = Url::parse(request.url);
    bool post = bool(request.form);
    for (int redirects = 0;; ++redirects) {
        std::string location;
        HttpResponse response = exchange(url, request, post, location);
        const int status = response.status;
        if (!request.followsRedirects || location.empty() || !(status == 301 || status == 302 || status == 303 || status == 307 || status == 308)) {
            return response;
        }
        if (redirects == MAX_REDIRECTS) {
            throw HttpError("Too many redirects from " + request.url);
        }
        url = url.resolve(location);
        post = post && status >= 307;
    }
}

} // namespace drftpd
