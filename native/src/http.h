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

#include <cstdint>
#include <memory>
#include <optional>
#include <stdexcept>
#include <string>

namespace drftpd {

class DataStream;

struct HttpError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

/** http://host[:port]/path?query, or https. */
struct Url {
    bool secure = false;
    std::string host; // an IPv6 address without its brackets
    uint16_t port = 0;
    std::string target; // path and query, as sent

    static Url parse(const std::string &text); // throws HttpError
    /** The address that a link or a Location header on this page leads to. */
    Url resolve(const std::string &reference) const;
    std::string authority() const; // host and port, as in the Host header
    bool sameServer(const Url &o) const { return secure == o.secure && host == o.host && port == o.port; }
};

struct HttpRequest {
    std::string url;
    std::optional<std::string> form; // the body of a POST, already encoded; without it the request is a GET
    std::string accept = "*/*";
    std::string authorization; // the header, when it is not empty
    bool followsRedirects = true;
    int connectTimeout = 5000;   // milliseconds
    int responseTimeout = 60000; // milliseconds without any data
    int64_t maxBody = 64 << 10;  // a longer body is an error
    bool keepBody = true;        // false: only count its bytes
};

struct HttpResponse {
    int status = 0;
    int64_t length = 0; // of the body
    std::string body;
};

/**
 * A small HTTP/1.1 client for one thread. It keeps its connection for the next request to the same server, follows
 * redirects, and checks the certificate of an https server against the CAs of the system.
 */
class HttpClient {
public:
    HttpClient();
    ~HttpClient();

    HttpResponse request(const HttpRequest &request); // throws HttpError or NetError

private:
    struct Connection;

    HttpResponse exchange(const Url &url, const HttpRequest &request, bool post, std::string &location);

    std::unique_ptr<Connection> _connection;
};

/** Encodes a value for application/x-www-form-urlencoded. */
std::string formEncode(std::string_view value);

} // namespace drftpd
