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
#include "connection.h"

#include <algorithm>
#include <poll.h>

namespace drftpd {

namespace {

constexpr int CONNECT_MILLIS = 30000, LOGIN_MILLIS = 5 * 60 * 1000;
constexpr size_t LONGEST_INPUT = 64 * 1024;
constexpr int MOST_NICKS = 50;

std::string hint(const IrcServer &server) {
    const std::string key = server.key();
    return server.trust() == IrcServer::Trust::Pinned
            ? "Only the certificate of " + key + ".ssl.fingerprint is accepted"
            : "It has to come from a CA that the system trusts (or be in config/plugins/irc/certs with "
              "ssl.strictTrust=true) and be valid for " + server.host + ". For a self-signed certificate set "
              + key + ".ssl.fingerprint";
}

/** Connects to the first address that answers. */
Fd connectToHost(const IrcServer &server, const std::string &bindHost, const std::atomic<bool> &stop) {
    std::optional<Address> from;
    if (!bindHost.empty()) {
        from = Address::resolve(bindHost);
    }
    std::string problem = server.host + " has no address" + (from ? " that fits bind.host" : "");
    for (const Address &address : Address::resolveAll(server.host)) {
        if (from && from->isV6() != address.isV6()) {
            continue;
        }
        try {
            return connectTo(address, uint16_t(server.port), from, 0, CONNECT_MILLIS, stop);
        } catch (const NetError &e) {
            problem = e.what();
        }
        if (stop) {
            break;
        }
    }
    throw NetError(problem);
}

} // namespace

IrcConnection::IrcConnection(const BotConfig &config, const IrcServer &server, const Properties &masterConfig,
                             bool withSasl, const std::atomic<bool> &stop)
    : _config(config), _server(server), _usesSasl(withSasl), _charset(config.charset), _stop(stop) {
    const bool showsCertificate = _usesSasl && server.mechanism() == SaslMechanism::External;
    std::shared_ptr<TlsContext> tls;
    try {
        tls = server.tls(masterConfig, showsCertificate);
    } catch (const std::exception &e) { // a file that can not be read, for example
        throw SaslError(e.what());
    }
    _stream = std::make_unique<DataStream>(connectToHost(server, config.bindHost, stop), tls, true, stop);
    if (!tls) {
        return;
    }
    try {
        _stream->handshake(CONNECT_MILLIS);
    } catch (const CertificateError &e) {
        throw NetError(std::string(e.what()) + ". " + hint(server));
    } catch (const NetError &e) {
        if (showsCertificate && !stop) {
            throw ClientCertificateError(std::string("maybe the server does not want the certificate: ") + e.what());
        }
        throw;
    }
    if (server.trust() == IrcServer::Trust::Unverified) {
        logInfo(server.name() + " has a certificate that is not verified; to accept only this one, set " + server.key()
                + ".ssl.fingerprint=" + _stream->peerFingerprint());
    }
}

void IrcConnection::send(const std::string &line) {
    const std::string bytes = oneLine(_charset.encode(line), _config.longestLine - 2) + "\r\n";
    auto end = Clock::now() + std::chrono::seconds(30);
    for (size_t sent = 0; sent < bytes.size();) {
        sent += _stream->write(bytes.data() + sent, bytes.size() - sent, 1000);
        if (Clock::now() > end || _stop) {
            throw NetError("The server does not read");
        }
    }
}

std::optional<IrcLine> IrcConnection::read(int timeoutMillis, int otherFd) {
    for (bool hasWaited = false;; hasWaited = true) {
        char buffer[4096];
        while (_lines.empty()) {
            long n = _stream->read(buffer, sizeof buffer, 0);
            if (n < 0) {
                break;
            }
            if (n == 0) {
                throw NetError("The server has closed the connection");
            }
            _input.append(buffer, size_t(n));
            size_t start = 0;
            for (size_t end; (end = _input.find('\n', start)) != std::string::npos; start = end + 1) {
                std::string line = _input.substr(start, end - start);
                std::erase(line, '\r');
                if (!trim(line).empty()) {
                    _lines.push_back(line);
                }
            }
            _input.erase(0, start);
            if (_input.size() > LONGEST_INPUT) {
                throw NetError("The server has sent a line that is too long");
            }
        }
        if (!_lines.empty()) {
            IrcLine line(_charset.decode(_lines.front()));
            _lines.pop_front();
            return line;
        }
        if (hasWaited) {
            return std::nullopt;
        }
        pollfd fds[2] = {{_stream->fd(), POLLIN, 0}, {otherFd, POLLIN, 0}};
        poll(fds, 2, timeoutMillis);
        if (_stop) {
            throw NetError("The connection is not wanted any more");
        }
    }
}

void IrcConnection::quit(const std::string &message) {
    send("QUIT :" + message);
    _stream->finish();
}

// ---- login ----

/** One that is for the bot: it answers PING, and does all that SASL needs. */
IrcLine IrcConnection::readForLogin(Sasl *sasl) {
    auto end = Clock::now() + std::chrono::milliseconds(LOGIN_MILLIS);
    auto endOfSasl = Clock::now() + std::chrono::milliseconds(Sasl::TIMEOUT_MILLIS);
    while (Clock::now() < end) {
        std::optional<IrcLine> line;
        try {
            line = read(200);
        } catch (const NetError &e) {
            if (sasl && sasl->isPending() && !_stop) {
                sasl->giveUp(e.what());
                handleSasl(*sasl, {});
            }
            throw;
        }
        if (!line) {
            if (sasl && Clock::now() > endOfSasl) {
                handleSasl(*sasl, sasl->timedOut());
            }
        } else if (line->command == "PING") {
            send("PONG :" + line->last());
        } else if (std::optional<Sasl::Lines> answer = sasl ? sasl->handle(*line) : std::nullopt) {
            handleSasl(*sasl, *answer);
        } else {
            if (sasl) {
                handleSasl(*sasl, {}); // the line can be the end of it, without being for SASL alone
            }
            return *line;
        }
    }
    throw NetError("The server does not answer");
}

void IrcConnection::handleSasl(Sasl &sasl, const Sasl::Lines &answer) {
    for (const std::string &line : answer) {
        send(line);
    }
    if (!sasl.isAborted()) {
        return;
    }
    if (_server.mechanism() == SaslMechanism::External && !_server.hasSaslRequired) {
        throw ClientCertificateError(sasl.problem());
    }
    throw SaslError(sasl.problem());
}

std::vector<IrcLine> IrcConnection::login() {
    std::vector<IrcLine> lines;
    if (!_server.password.empty()) {
        send("PASS " + _server.password);
    }
    std::unique_ptr<Sasl> sasl;
    if (_usesSasl) {
        sasl = std::make_unique<Sasl>(_server.mechanism(), _server.saslUser, _server.saslPassword,
                                      _server.hasSaslRequired);
        handleSasl(*sasl, sasl->start());
    }
    nick = _config.nick;
    send("NICK " + nick);
    send("USER " + _config.user + " 8 * :" + _config.realName);

    size_t longestNick = 0; // not known before the server cuts one
    for (int tries = 1;;) {
        const IrcLine line = readForLogin(sasl.get());
        const std::string &code = line.command;
        lines.push_back(line);
        if (code == "001" && !line.param(0).empty()) {
            nick = line.param(0);
        } else if (code == "004") {
            break;
        } else if (code == "433") {
            if (!_config.takesOtherNick || ++tries > MOST_NICKS) {
                throw NetError("The nick " + nick + " is in use");
            }
            if (const std::string &tried = line.param(1); !tried.empty() && tried.size() < nick.size()) {
                longestNick = tried.size();
            }
            nick = otherNick(_config.nick, tries, longestNick);
            send("NICK " + nick);
        } else if (code == "ERROR" || (code.size() == 3 && (code[0] == '4' || code[0] == '5') && code != "439")) {
            throw NetError("The server refuses the bot: " + code + " " + line.last());
        }
    }
    if (sasl && !sasl->isAuthenticated()) {
        logWarn("Connected to " + _server.name() + " without SASL: " + sasl->problem());
    }

    send("WHOIS " + nick);
    for (;;) {
        const IrcLine line = readForLogin(nullptr);
        const std::string &code = line.command;
        if (code == "311" && line.params.size() >= 4) {
            mask = line.param(1) + "!" + line.param(2) + "@" + line.param(3);
            break;
        } else if (code == "318" || code[0] == '4' || code[0] == '5') {
            break;
        }
        lines.push_back(line);
    }
    return lines;
}

} // namespace drftpd
