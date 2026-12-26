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
#include "net.h"

#include <algorithm>
#include <arpa/inet.h>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/ip.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <random>
#include <unistd.h>

namespace drftpd {

// ---- Address ----

Address Address::of(const sockaddr_storage &sa) {
    Address a;
    if (sa.ss_family == AF_INET) {
        memcpy(a._bytes.data(), &reinterpret_cast<const sockaddr_in &>(sa).sin_addr, 4);
        return a;
    }
    const in6_addr &v6 = reinterpret_cast<const sockaddr_in6 &>(sa).sin6_addr;
    if (IN6_IS_ADDR_V4MAPPED(&v6)) {
        memcpy(a._bytes.data(), v6.s6_addr + 12, 4);
    } else {
        a._v6 = true;
        memcpy(a._bytes.data(), v6.s6_addr, 16);
    }
    return a;
}

std::optional<Address> Address::parse(const std::string &literal) {
    sockaddr_storage sa{};
    if (inet_pton(AF_INET, literal.c_str(), &reinterpret_cast<sockaddr_in &>(sa).sin_addr) == 1) {
        sa.ss_family = AF_INET;
        return of(sa);
    }
    if (inet_pton(AF_INET6, literal.c_str(), &reinterpret_cast<sockaddr_in6 &>(sa).sin6_addr) == 1) {
        sa.ss_family = AF_INET6;
        return of(sa);
    }
    return std::nullopt;
}

static std::vector<Address> lookup(const std::string &host, std::string &error) {
    addrinfo hints{}, *found = nullptr;
    hints.ai_socktype = SOCK_STREAM;
    int rc = getaddrinfo(host.c_str(), nullptr, &hints, &found);
    if (rc != 0) {
        error = gai_strerror(rc);
        return {};
    }
    std::vector<Address> addresses;
    for (addrinfo *i = found; i; i = i->ai_next) {
        if (i->ai_family == AF_INET || i->ai_family == AF_INET6) {
            sockaddr_storage sa{};
            memcpy(&sa, i->ai_addr, i->ai_addrlen);
            addresses.push_back(Address::of(sa));
        }
    }
    freeaddrinfo(found);
    std::stable_partition(addresses.begin(), addresses.end(), [](const Address &a) { return !a.isV6(); });
    return addresses;
}

Address Address::resolve(const std::string &host) {
    return resolveAll(host)[0];
}

std::vector<Address> Address::resolveAll(const std::string &host) {
    if (auto literal = parse(host)) {
        return {*literal};
    }
    std::string error = "no address";
    std::vector<Address> addresses = lookup(host, error);
    if (addresses.empty()) {
        throw NetError(host + ": " + error);
    }
    return addresses;
}

Address Address::peerOf(int fd) {
    sockaddr_storage sa{};
    socklen_t length = sizeof sa;
    if (getpeername(fd, reinterpret_cast<sockaddr *>(&sa), &length) != 0) {
        throw NetError("getpeername: " + errnoText(errno));
    }
    return of(sa);
}

Address Address::localOf(int fd) {
    sockaddr_storage sa{};
    socklen_t length = sizeof sa;
    if (getsockname(fd, reinterpret_cast<sockaddr *>(&sa), &length) != 0) {
        throw NetError("getsockname: " + errnoText(errno));
    }
    return of(sa);
}

bool Address::isWildcard() const {
    return std::all_of(_bytes.begin(), _bytes.end(), [](uint8_t b) { return b == 0; });
}

std::string Address::text() const {
    if (!_v6) {
        char buffer[INET_ADDRSTRLEN];
        return inet_ntop(AF_INET, _bytes.data(), buffer, sizeof buffer);
    }
    int groups[8], bestStart = -1, bestLength = 1;
    for (int i = 0; i < 8; i++) {
        groups[i] = _bytes[2 * i] << 8 | _bytes[2 * i + 1];
    }
    for (int i = 0; i < 8; i++) {
        int start = i;
        while (i < 8 && groups[i] == 0) {
            i++;
        }
        if (i - start > bestLength) {
            bestStart = start;
            bestLength = i - start;
        }
    }
    std::string s;
    for (int i = 0; i < 8; i++) {
        if (i == bestStart) {
            s += "::";
            i += bestLength - 1;
            continue;
        }
        if (!s.empty() && s.back() != ':') {
            s += ':';
        }
        char group[8];
        snprintf(group, sizeof group, "%x", groups[i]);
        s += group;
    }
    return s;
}

std::string Address::longText() const {
    if (!_v6) {
        return text();
    }
    std::string s;
    for (int i = 0; i < 8; i++) {
        char group[8];
        snprintf(group, sizeof group, i ? ":%x" : "%x", _bytes[2 * i] << 8 | _bytes[2 * i + 1]);
        s += group;
    }
    return s;
}

std::string Address::hostName() const {
    sockaddr_storage sa{};
    socklen_t length = toSockaddr(sa, 0);
    char host[NI_MAXHOST];
    if (getnameinfo(reinterpret_cast<sockaddr *>(&sa), length, host, sizeof host, nullptr, 0, NI_NAMEREQD) != 0) {
        return {};
    }
    std::string error;
    for (const Address &a : lookup(host, error)) {
        if (a == *this) {
            return host;
        }
    }
    return {};
}

bool Address::inNetwork(const std::string &range) const {
    size_t slash = range.find('/');
    if (slash == std::string::npos) {
        return false;
    }
    auto network = parse(range.substr(0, slash));
    std::string prefix = range.substr(slash + 1);
    if (!network || prefix.empty() || prefix.size() > 3 || prefix.find_first_not_of("0123456789") != std::string::npos
            || (!network->isV6() && range.find(':') != std::string::npos)) {
        return false;
    }
    int bits = std::stoi(prefix);
    if (bits > (network->isV6() ? 128 : 32) || network->isV6() != isV6()) {
        return false;
    }
    for (int i = 0; i < bits; i++) {
        int mask = 0x80 >> i % 8;
        if ((_bytes[i / 8] & mask) != (network->_bytes[i / 8] & mask)) {
            return false;
        }
    }
    return true;
}

socklen_t Address::toSockaddr(sockaddr_storage &sa, uint16_t port) const {
    sa = {};
    sa.ss_family = sa_family_t(family());
    if (_v6) {
        auto &v6 = reinterpret_cast<sockaddr_in6 &>(sa);
        v6.sin6_port = htons(port);
        memcpy(&v6.sin6_addr, _bytes.data(), 16);
        return sizeof v6;
    }
    auto &v4 = reinterpret_cast<sockaddr_in &>(sa);
    v4.sin_port = htons(port);
    memcpy(&v4.sin_addr, _bytes.data(), 4);
    return sizeof v4;
}

// ---- BindAddresses ----

static std::runtime_error invalidBind(const std::string &key, const std::string &value, const std::string &why) {
    const char *file = key.starts_with("master.") ? "master.conf" : "slave.conf";
    return std::runtime_error("Invalid " + key + "='" + value + "' in " + file + ": " + why);
}

static Address resolveBind(const std::string &key, const std::string &value, const std::string &entry) {
    if (entry.find('%') != std::string::npos) {
        throw invalidBind(key, value, "IPv6 zone ids (scoped addresses such as fe80::1%eth0) are not supported, give "
                "a global or unique local address");
    }
    try {
        return Address::resolve(entry);
    } catch (const NetError &e) {
        throw invalidBind(key, value, "'" + entry + "' is not an IP address and cannot be resolved ("
                + std::string(e.what()) + ")");
    }
}

BindAddresses BindAddresses::resolve(const Properties &p, const std::string &key) {
    BindAddresses b;
    b._key = key;
    std::string value = trim(p.get(key, ""));
    if (value.empty()) {
        return b;
    }
    b._list = value.find(',') != std::string::npos;
    for (const std::string &raw : split(value, ',')) {
        std::string entry = trim(raw);
        if (entry.empty()) {
            throw invalidBind(key, value, "the list has an empty entry, separate the addresses with one comma");
        }
        if (entry == "*") {
            throw invalidBind(key, value, "'*' (all interfaces) must stand alone, and not in bind.ip");
        }
        Address a = resolveBind(key, value, entry);
        if (b._list && a.isWildcard()) {
            throw invalidBind(key, value, "the entry '" + entry + "' is a wildcard address (every interface), it "
                    "can't be part of a list");
        }
        if (std::find(b._addresses.begin(), b._addresses.end(), a) != b._addresses.end()) {
            throw invalidBind(key, value, a.text() + " is in the list twice, list each address once");
        }
        b._addresses.push_back(a);
    }
    return b;
}

BindAddresses BindAddresses::resolveRole(const Properties &p, const std::string &key, const BindAddresses &fallback) {
    std::string value = trim(p.get(key, ""));
    if (value.empty()) {
        return fallback;
    }
    if (value == "*") {
        BindAddresses all;
        all._key = key;
        return all;
    }
    return resolve(p, key);
}

std::string BindAddresses::text() const {
    std::string s;
    for (const Address &a : _addresses) {
        s += (s.empty() ? "" : ", ") + a.text();
    }
    return s.empty() ? "all interfaces" : s;
}

std::optional<Address> BindAddresses::first() const {
    return _addresses.empty() ? std::nullopt : std::optional(_addresses[0]);
}

std::optional<Address> BindAddresses::forFamily(int family) const {
    if (_addresses.empty()) {
        return std::nullopt;
    }
    for (const Address &a : _addresses) {
        if (a.isWildcard() || a.family() == family) {
            return a;
        }
    }
    std::string name = family == AF_INET6 ? "IPv6" : "IPv4";
    logWarn("No " + name + " address in " + _key + " (" + text() + ") for an " + name
            + " connection: it is refused. Add one to " + _key + " if such connections should work");
    throw NetError("No local " + name + " address for this connection");
}

void BindAddresses::checkBindable() const {
    for (const Address &a : _addresses) {
        Fd fd(socket(a.family(), SOCK_STREAM, 0));
        sockaddr_storage sa;
        socklen_t length = a.toSockaddr(sa, 0);
        if (!fd || bind(fd.get(), reinterpret_cast<sockaddr *>(&sa), length) != 0) {
            throw invalidBind(_key, text(), "the address " + a.text() + " can't be bound on this host ("
                    + errnoText(errno) + "). Is it up (a VPN interface may come up later)?");
        }
    }
}

// ---- masks ----

static char lower(char c) {
    return c >= 'A' && c <= 'Z' ? char(c + 32) : c;
}

/** Matches one [...] at the start of pattern and moves it past; false for a set that is not closed. */
static bool matchSet(std::string_view &pattern, char c, bool ignoreCase, bool &matched) {
    size_t i = 1;
    bool negate = i < pattern.size() && (pattern[i] == '!' || pattern[i] == '^');
    i += negate;
    bool in = false;
    for (bool first = true; i < pattern.size() && (first || pattern[i] != ']'); first = false) {
        char from = pattern[i], to = from;
        if (i + 2 < pattern.size() && pattern[i + 1] == '-' && pattern[i + 2] != ']') {
            to = pattern[i + 2];
            i += 2;
        }
        i++;
        in = in || (c >= from && c <= to) || (ignoreCase && lower(c) >= lower(from) && lower(c) <= lower(to));
    }
    if (i >= pattern.size()) {
        return false;
    }
    pattern.remove_prefix(i + 1);
    matched = in != negate;
    return true;
}

bool globMatches(std::string_view pattern, std::string_view text, bool ignoreCase) {
    // on a mismatch only the last * has to be tried again
    std::optional<std::string_view> starPattern;
    std::string_view starText;
    for (;;) {
        bool ok = false;
        if (pattern.empty()) {
            ok = text.empty();
            if (ok) {
                return true;
            }
        } else if (pattern[0] == '*') {
            pattern.remove_prefix(1);
            starPattern = pattern;
            starText = text;
            continue;
        } else if (!text.empty()) {
            if (pattern[0] == '?') {
                size_t width = 0;
                nextCodePoint(text, width);
                pattern.remove_prefix(1);
                text.remove_prefix(width);
                continue;
            }
            if (pattern[0] == '[') {
                if (!matchSet(pattern, text[0], ignoreCase, ok)) {
                    return false;
                }
            } else {
                if (pattern[0] == '\\' && pattern.size() > 1 && strchr("*?[]\\", pattern[1])) {
                    pattern.remove_prefix(1);
                }
                ok = pattern[0] == text[0] || (ignoreCase && lower(pattern[0]) == lower(text[0]));
                pattern.remove_prefix(1);
            }
            if (ok) {
                text.remove_prefix(1);
                continue;
            }
        }
        if (!starPattern || starText.empty()) {
            return false;
        }
        starText.remove_prefix(1);
        pattern = *starPattern;
        text = starText;
    }
}

bool hostMaskMatches(const std::string &mask, const Address &address) {
    size_t at = mask.find('@');
    std::string host = at == std::string::npos ? mask : mask.substr(at + 1);
    if (host.empty() || host == "*") {
        return true;
    }
    if (host.find('/') != std::string::npos) {
        return address.inNetwork(host);
    }
    if (globMatches(host, address.text(), false) || globMatches(host, address.longText(), false)) {
        return true;
    }
    if (host.find_first_not_of("0123456789.*?") == std::string::npos) {
        return false; // a mask of digits is not one of a host name, no lookup needed
    }
    std::string name = address.hostName();
    return !name.empty() && globMatches(host, name, false);
}

// ---- sockets ----

void Fd::reset(int fd) {
    if (_fd >= 0) {
        close(_fd);
    }
    _fd = fd;
}

bool waitFor(int fd, short events, int timeoutMillis) {
    pollfd p{fd, events, 0};
    int rc = poll(&p, 1, timeoutMillis);
    if (rc < 0 && errno != EINTR) {
        throw NetError("poll: " + errnoText(errno));
    }
    return rc > 0;
}

static Fd newSocket(int family) {
    Fd fd(socket(family, SOCK_STREAM, 0));
    if (fd) {
        fcntl(fd.get(), F_SETFD, FD_CLOEXEC);
        fcntl(fd.get(), F_SETFL, fcntl(fd.get(), F_GETFL) | O_NONBLOCK);
    }
    return fd;
}

static void setOption(int fd, int level, int name, int value) {
    setsockopt(fd, level, name, &value, sizeof value); // best effort, like the Java slave
}

static void setBuffer(int fd, int bufferSize) {
    if (bufferSize > 0) {
        setOption(fd, SOL_SOCKET, SO_RCVBUF, bufferSize);
        setOption(fd, SOL_SOCKET, SO_SNDBUF, bufferSize);
    }
}

static void setDataOptions(int fd, bool v6) {
    setOption(fd, IPPROTO_TCP, TCP_NODELAY, 1);
    if (v6) {
        setOption(fd, IPPROTO_IPV6, IPV6_TCLASS, 0x08);
    } else {
        setOption(fd, IPPROTO_IP, IP_TOS, 0x08); // throughput
    }
}

static Fd listenOn(int port, int bufferSize, const std::optional<Address> &address, uint16_t &bound, int &error) {
    // without an address: one IPv6 socket that takes IPv4 as well, or IPv4 alone on a host without IPv6
    std::vector<Address> tries = address ? std::vector{*address}
            : std::vector{*Address::parse("::"), *Address::parse("0.0.0.0")};
    for (const Address &a : tries) {
        Fd fd = newSocket(a.family());
        sockaddr_storage sa;
        socklen_t length = a.toSockaddr(sa, uint16_t(port));
        if (fd) {
            setOption(fd.get(), SOL_SOCKET, SO_REUSEADDR, 1);
            if (a.isV6()) {
                setOption(fd.get(), IPPROTO_IPV6, IPV6_V6ONLY, 0);
            }
            setBuffer(fd.get(), bufferSize);
            if (bind(fd.get(), reinterpret_cast<sockaddr *>(&sa), length) == 0 && listen(fd.get(), 1) == 0) {
                length = sizeof sa;
                getsockname(fd.get(), reinterpret_cast<sockaddr *>(&sa), &length);
                bound = ntohs(a.isV6() ? reinterpret_cast<sockaddr_in6 &>(sa).sin6_port
                                       : reinterpret_cast<sockaddr_in &>(sa).sin_port);
                return fd;
            }
        }
        error = errno;
        if (error != EAFNOSUPPORT && error != EADDRNOTAVAIL) {
            break;
        }
    }
    return Fd();
}

Fd listenInRange(int minPort, int maxPort, int bufferSize, const std::optional<Address> &bind, uint16_t &port) {
    static thread_local std::mt19937 random{std::random_device{}()};
    int count = maxPort - minPort + 1, error = 0;
    int start = std::uniform_int_distribution<>(0, count - 1)(random);
    for (int i = 0; i < count; i++) {
        if (Fd fd = listenOn(minPort + (start + i) % count, bufferSize, bind, port, error)) {
            return fd;
        }
        if (error == EMFILE || error == ENFILE) {
            break;
        }
    }
    if (minPort == 0) {
        throw NetError("Unable to bind an anonymous port: " + errnoText(error));
    }
    throw NetError("PortRange exhausted, no port from " + std::to_string(minPort) + " to " + std::to_string(maxPort)
            + " is free (" + errnoText(error) + ")");
}

/** Waits in short steps, so that an aborted transfer ends at once. */
static void waitOrThrow(int fd, short events, int timeoutMillis, const std::atomic<bool> &stop,
                        const char *timeoutMessage) {
    auto end = Clock::now() + std::chrono::milliseconds(timeoutMillis);
    while (!waitFor(fd, events, 100)) {
        if (stop) {
            throw NetError("Transfer was aborted");
        }
        if (Clock::now() >= end) {
            throw NetError(timeoutMessage);
        }
    }
    if (stop) {
        throw NetError("Transfer was aborted");
    }
}

Fd acceptOne(int listener, int timeoutMillis, const std::atomic<bool> &stop) {
    for (;;) {
        waitOrThrow(listener, POLLIN, timeoutMillis, stop, "Accept timed out");
        sockaddr_storage sa{};
        socklen_t length = sizeof sa;
        Fd fd(accept(listener, reinterpret_cast<sockaddr *>(&sa), &length));
        if (fd) {
            fcntl(fd.get(), F_SETFD, FD_CLOEXEC);
            fcntl(fd.get(), F_SETFL, fcntl(fd.get(), F_GETFL) | O_NONBLOCK);
            setDataOptions(fd.get(), sa.ss_family == AF_INET6);
            return fd;
        }
        if (errno != EAGAIN && errno != EWOULDBLOCK && errno != ECONNABORTED && errno != EINTR) {
            throw NetError("accept: " + errnoText(errno));
        }
    }
}

Fd connectTo(const Address &to, uint16_t port, const std::optional<Address> &bindTo, int bufferSize,
             int timeoutMillis, const std::atomic<bool> &stop) {
    Fd fd = newSocket(to.family());
    if (!fd) {
        throw NetError("socket: " + errnoText(errno));
    }
    setBuffer(fd.get(), bufferSize);
    sockaddr_storage sa;
    if (bindTo && !bindTo->isWildcard()) {
        socklen_t length = bindTo->toSockaddr(sa, 0);
        if (bind(fd.get(), reinterpret_cast<sockaddr *>(&sa), length) != 0) {
            throw NetError("Unable to bind to " + bindTo->text() + ": " + errnoText(errno));
        }
    }
    setDataOptions(fd.get(), to.isV6());
    socklen_t length = to.toSockaddr(sa, port);
    if (connect(fd.get(), reinterpret_cast<sockaddr *>(&sa), length) != 0) {
        if (errno != EINPROGRESS) {
            throw NetError("Connect failed: " + errnoText(errno));
        }
        waitOrThrow(fd.get(), POLLOUT, timeoutMillis, stop, "Connect timed out");
        int error = 0;
        length = sizeof error;
        getsockopt(fd.get(), SOL_SOCKET, SO_ERROR, &error, &length);
        if (error) {
            throw NetError("Connect failed: " + errnoText(error));
        }
    }
    return fd;
}

} // namespace drftpd
