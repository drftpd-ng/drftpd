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
#include "session.h"

#include "master.h"

#include <algorithm>
#include <cerrno>
#include <fcntl.h>
#include <poll.h>
#include <unistd.h>

namespace drftpd {

namespace {

size_t maxLineLength(const Properties &config) {
    try {
        return size_t(std::clamp<int64_t>(parseLong(trim(config.get("control.line.max", "65536"))), 512, 1048576));
    } catch (const std::invalid_argument &) {
        logWarn("control.line.max in master.conf is not a number, using 65536");
        return 65536;
    }
}

std::string listText(const std::vector<std::string> &items) {
    std::string text;
    for (const std::string &item : items) {
        text += (text.empty() ? "" : ", ") + item;
    }
    return "[" + text + "]";
}

/** Without the bytes that Telnet sends before an urgent ABOR. */
std::string cleanLine(const std::string &line) {
    size_t start = 0;
    while (line.compare(start, 2, "\u00FF") == 0 && line.size() >= start + 4) {
        start += 4;
    }
    return trim(line.substr(start));
}

std::string textOf(const Json &json) {
    return json.type() == "date" ? formatDate(json.number())
            : json.kind() == Json::Object && json.find("value") ? json.at("value").text() : json.text();
}

} // namespace

std::string formatReply(const Reply &reply) {
    std::vector<std::string> lines;
    auto add = [&](const std::string &text) {
        std::vector<std::string> parts = split(text, '\n');
        while (parts.size() > 1 && trim(parts.back()).empty()) {
            parts.pop_back();
        }
        for (std::string &part : parts) {
            part.resize(part.size() - (!part.empty() && part.back() == '\r'));
            lines.push_back(std::move(part));
        }
    };
    for (const std::string &line : reply.lines) {
        add(line);
    }
    std::string last = reply.text;
    size_t newline = last.find('\n');
    if (newline != std::string::npos) {
        add(last.substr(newline + 1));
        last.resize(newline);
    }
    std::string code = std::to_string(reply.code), result;
    if (last.empty() && lines.empty()) {
        last = "No text specified";
    }
    for (const std::string &line : lines) {
        result += code + "- " + line + "\r\n";
    }
    return result + code + " " + last + "\r\n";
}

bool TransferPlan::isForListing() const {
    return pretCommand == "LIST" || pretCommand == "NLST" || pretCommand == "MLSD";
}

Session::Session(Master &master, uint64_t id, Fd fd, const Address &from, bool isBouncer)
    : master(master), id(id), isBouncer(isBouncer), address(from), _stream(std::move(fd), nullptr, false, _stopping),
      _maxLine(maxLineLength(*master.config())), _lastActive(nowMillis()) {
    int fds[2];
    if (pipe(fds) != 0) {
        throw NetError("Cannot make a pipe: " + errnoText(errno));
    }
    for (int i = 0; i < 2; i++) {
        _wake[i].reset(fds[i]);
        fcntl(fds[i], F_SETFD, FD_CLOEXEC);
        fcntl(fds[i], F_SETFL, O_NONBLOCK);
    }
}

Session::Session(Master &master, uint64_t id, const std::string &user)
    : master(master), id(id), isBouncer(false), address(*Address::parse("127.0.0.1")),
      _stream(Fd(), nullptr, false, _stopping), _maxLine(0), _user(user), _lastActive(nowMillis()) {}

Session::~Session() = default;

void Session::stop(const std::string &message) {
    std::shared_ptr<SlaveTransfer> transfer;
    {
        std::lock_guard lock(_mutex);
        if (_stopping) {
            return;
        }
        _stopMessage = message;
        _stopping = true;
        transfer = _transfer;
    }
    if (transfer) {
        transfer->abort("Your connection is being shutdown");
    }
    (void) !write(_wake[1].get(), "x", 1);
}

Session::Info Session::info() const {
    std::lock_guard lock(_mutex);
    Info info;
    info.id = id;
    info.user = _user;
    info.address = (clientAddress ? *clientAddress : address).text();
    info.command = _command;
    info.directory = _directory;
    info.client = _client.name;
    info.lastActive = _lastActive;
    info.executing = _executing;
    if (_transfer) {
        SlaveTransfer::Status status = _transfer->status();
        info.direction = _transfer->direction();
        info.file = _transferPath;
        info.slave = _transfer->slaveName();
        info.speed = status.speed();
        info.transferred = status.transferred;
        info.elapsed = status.elapsed;
    }
    return info;
}

std::string Session::user() const {
    std::lock_guard lock(_mutex);
    return _user;
}

void Session::setUser(const std::string &name) {
    std::lock_guard lock(_mutex);
    _user = name;
}

void Session::loggedIn(const std::string &name, const std::string &directory) {
    std::lock_guard lock(_mutex);
    _user = name;
    _directory = directory;
    _client = {_client.name, "", 0, false};
    logClient();
}

void Session::setClient(const std::string &name) {
    constexpr size_t LONGEST = 64;
    std::string clean;
    for (char c : name) {
        if (c >= ' ' && c <= '~' && c != '$' && clean.size() < LONGEST && (c != ' ' || !clean.empty())) {
            clean += c;
        }
    }
    std::lock_guard lock(_mutex);
    _client.name = trim(clean);
    if (!_user.empty()) {
        logClient();
    }
}

void Session::logClient() {
    constexpr int MOST_CHANGES = 3; // it can send CLNT as often as it likes
    if (_client.name.empty() || _client.name == _client.logged || _client.changes > MOST_CHANGES) {
        return;
    }
    logInfo("'" + _user + "' " + (_client.logged.empty() ? "uses FTP client '" : "changed the FTP client name to '")
            + _client.name + "'");
    _client.logged = _client.name;
    _client.changes++;
}

std::string Session::takeClient() {
    std::lock_guard lock(_mutex);
    if (_user.empty() || _client.name.empty() || _client.isTold) {
        return "";
    }
    _client.isTold = true;
    return _client.name;
}

void Session::userRenamed(const std::string &from, const std::string &to) {
    std::lock_guard lock(_mutex);
    _user = _user == from ? to : _user;
}

std::string Session::directory() const {
    std::lock_guard lock(_mutex);
    return _directory;
}

void Session::changeDirectory(const std::string &path) {
    std::lock_guard lock(_mutex);
    _directory = path;
}

Address Session::localAddress() const {
    return Address::localOf(_stream.fd());
}

void Session::resetPlan() {
    if (plan.transfer) {
        plan.transfer->abort("reset");
    }
    plan = TransferPlan();
}

// ---- texts ----

Values Session::values(const std::optional<User> &user) {
    Values values;
    if (!user) {
        return values;
    }
    for (const Metadata::Item &item : user->data.items()) {
        std::string name = item.owner + "@" + item.key;
        values[name] = item.key == "nukedBytes" ? formatBytes(item.value.number()) : textOf(item.value);
    }
    int64_t bytes = user->uploaded.bytes[0] + user->downloaded.bytes[0];
    int64_t millis = user->uploaded.millis[0] + user->downloaded.millis[0];
    std::string masks;
    for (const HostMask &mask : user->masks) {
        masks += (masks.empty() ? "" : "  ") + mask.text();
    }
    Values more{{"user", user->name}, {"username", user->name}, {"idletime", std::to_string(user->idleTime)},
            {"credits", formatBytes(user->credits)},
            {"monthlyallotment", std::to_string(user->number("monthly_allotment"))},
            {"ratio", formatFloat(float(user->ratio()))}, {"tagline", user->text("tagline")},
            {"uploaded", formatBytes(user->uploaded.bytes[0])}, {"downloaded", formatBytes(user->downloaded.bytes[0])},
            {"group", user->group}, {"groups", listText(user->groups)},
            {"averagespeed", formatBytes(millis <= 0 ? 0 : std::max<int64_t>(bytes, 0) / (millis / 1000 + 1))},
            {"ipmasks", masks}, {"isbanned", user->number("ban_time") > nowMillis() ? "true" : "false"}};
    more.merge(values);
    return more;
}

std::string Session::text(const std::string &key, Values more) const {
    std::string name = user();
    more.merge(values(name.empty() ? std::nullopt : master.accounts.user(name)));
    return format(key, more);
}

std::shared_ptr<const CommandBlocks> Session::commandBlocks() const {
    return master.commands.blocks();
}

std::string Session::format(const std::string &key, const Values &values) const {
    return master.theme()->format(key, values);
}

// ---- the control connection ----

void Session::send(const std::string &bytes) {
    auto end = Clock::now() + std::chrono::seconds(30);
    for (size_t sent = 0; sent < bytes.size();) {
        sent += _stream.write(bytes.data() + sent, bytes.size() - sent, 1000);
        if (Clock::now() > end) {
            throw NetError("The client does not read its replies");
        }
    }
}

void Session::print(const Reply &reply) {
    printText(formatReply(reply));
}

void Session::printText(const std::string &text) {
    send(toLatin1(text));
}

void Session::startTls(const Reply &reply) {
    print(reply);
    _input.clear(); // nothing that came before the handshake counts
    _lines.clear();
    _stream.startTls(master.controlTls, false);
    _stream.handshake(10000);
    certificate = canonicalFingerprint(_stream.peerFingerprint());
}

void Session::readInput() {
    char buffer[4096];
    try {
        for (;;) {
            long n = _stream.read(buffer, sizeof buffer, 0);
            if (n < 0) {
                break;
            }
            if (n == 0) {
                _closed = true;
                break;
            }
            for (long i = 0; i < n; i++) {
                char c = buffer[i];
                bool ends = c == '\r' || (c == '\n' && !_afterReturn);
                if (ends) {
                    _lines.push_back(fromLatin1(_input));
                    _input.clear();
                } else if (c != '\n' && c != '\0') {
                    _input += c;
                }
                _afterReturn = c == '\r';
            }
            if (_input.size() > _maxLine || _lines.size() > 1000) {
                _tooLong = true;
                break;
            }
        }
    } catch (const NetError &e) {
        logDebug("Connection " + std::to_string(id) + ": " + e.what());
        _closed = true;
    }
}

void Session::waitForInput(int timeoutMillis, int otherFd) {
    pollfd fds[3] = {{_stream.fd(), POLLIN, 0}, {_wake[0].get(), POLLIN, 0}, {otherFd, POLLIN, 0}};
    if (_closed || _tooLong) {
        fds[0].fd = -1;
    }
    if (_stopping) {
        fds[1].fd = -1;
    }
    if (poll(fds, 3, timeoutMillis) > 0 && fds[0].revents) {
        readInput();
    }
}

std::optional<std::string> Session::nextLine() {
    int64_t idleSince = nowMillis();
    while (!_stopping) {
        if (!_lines.empty()) {
            std::string line = cleanLine(_lines.front());
            _lines.pop_front();
            if (!line.empty()) {
                return line;
            }
            continue;
        }
        if (_tooLong) {
            print({500, "Command line too long."});
            stop("Command line too long");
            break;
        }
        if (_closed) {
            break;
        }
        waitForInput(1000);
        std::string name = user();
        int64_t limit = 60;
        if (!name.empty()) {
            std::optional<User> account = master.accounts.user(name);
            limit = account ? account->idleTime : 0;
        }
        if (limit > 0 && _lines.empty() && nowMillis() - idleSince >= limit * 1000) {
            stop("IdleTimeout");
        }
    }
    return std::nullopt;
}

bool Session::takeAbort() {
    auto abort = std::find_if(_lines.begin(), _lines.end(),
                              [](const std::string &line) { return equalsIgnoreCase(cleanLine(line), "ABOR"); });
    if (abort == _lines.end()) {
        return false;
    }
    _lines.erase(abort);
    return true;
}

bool Session::shouldStop() {
    waitForInput(0);
    if (!_aborted && takeAbort()) {
        _aborted = true;
        print({426, "Command aborted."});
        print({226, "ABOR command successful"});
    }
    return _aborted || _closed || _stopping;
}

void Session::waitFor(const std::shared_ptr<SlaveTransfer> &transfer, const std::string &path,
                      const std::function<void()> &update) {
    {
        std::lock_guard lock(_mutex);
        _transfer = transfer;
        _transferPath = path;
    }
    bool stopped = false;
    auto nextUpdate = Clock::now() + std::chrono::milliseconds(500);
    while (!transfer->status().finished) {
        auto left = std::chrono::duration_cast<std::chrono::milliseconds>(nextUpdate - Clock::now()).count();
        waitForInput(int(std::clamp<int64_t>(left, 0, 500)), transfer->endedFd());
        if ((_closed || _stopping) && !stopped) {
            stopped = true;
            transfer->abort(_stopping ? "Your connection is being shutdown" : "The client closed its connection");
        }
        if (takeAbort()) {
            _aborted = true;
            transfer->abort("Transfer aborted");
            print({426, "Connection closed; transfer aborted."});
            print({226, "ABOR command successful"});
        }
        if (Clock::now() >= nextUpdate) {
            update();
            nextUpdate = Clock::now() + std::chrono::milliseconds(500);
        }
    }
    std::lock_guard lock(_mutex);
    _transfer = nullptr;
}

bool Session::admit() {
    if (isBouncer) {
        return true;
    }
    bool needsIdent = false;
    if (!master.accounts.knowsAddress(address, needsIdent)) {
        return false;
    }
    if (needsIdent) {
        int64_t timeout = 2000;
        try {
            timeout = parseLong(trim(master.config()->get("ident.lookup.timeout", "2000")));
        } catch (const std::invalid_argument &) {
        }
        ident = askIdent(_stream.fd(), int(std::clamp<int64_t>(timeout, 1, 60000)));
    }
    return master.accounts.knowsAddress(address, ident);
}

void Session::execute(const std::string &line) {
    size_t space = line.find(' ');
    auto upper = [](std::string s) {
        std::transform(s.begin(), s.end(), s.begin(), [](char c) { return c >= 'a' && c <= 'z' ? c - 32 : c; });
        return s;
    };
    std::string name = upper(line.substr(0, space));
    if (name == "SITE" && space != std::string::npos) {
        size_t start = line.find_first_not_of(' ', space);
        space = line.find(' ', start);
        name += " " + upper(line.substr(start, space == std::string::npos ? space : space - start));
    }
    Call call{master, *this, name, space == std::string::npos ? "" : line.substr(space + 1), user()};
    {
        std::lock_guard lock(_mutex);
        _command = name;
        _executing = true;
    }
    _aborted = false;
    std::optional<Reply> reply = master.commands.run(call);
    if (reply && !_aborted && !_closed) {
        print(*reply);
    }
    {
        std::lock_guard lock(_mutex);
        _executing = false;
        _lastActive = nowMillis();
    }
    if (loginFailed) {
        stop("Closing Connection");
    }
}

void Session::run() {
    std::string from = master.permissions()->hideIps ? "<iphidden>" : address.text();
    try {
        if (!admit()) {
            logInfo("Refused a connection from " + from + ": no user has a mask for this address");
            return;
        }
        logDebug("Connection " + std::to_string(id) + " from " + from);
        print({220, master.permissions()->loginPrompt});
        while (std::optional<std::string> line = nextLine()) {
            execute(*line);
        }
        if (!_closed) {
            std::string message;
            {
                std::lock_guard lock(_mutex);
                message = _stopMessage;
            }
            print({421, message.empty() ? "Connection closing" : message});
        }
        if (_tooLong) { // let the client read this before what it still sends resets the connection
            shutdown(_stream.fd(), SHUT_WR);
        }
    } catch (const std::exception &e) {
        logDebug("Connection " + std::to_string(id) + " from " + from + " ended: " + e.what());
    }
    resetPlan();
    std::string name = user();
    if (!name.empty()) {
        master.accounts.update(name, [](User &u) { u.setDate("lastseen", nowMillis()); });
        plugin::Event event{plugin::Event::Logout};
        event.user = name;
        master.publish(event);
    }
}

} // namespace drftpd
