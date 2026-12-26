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

#include <memory>
#include <optional>
#include <string>
#include <vector>

namespace drftpd {

/** A line from an IRC server. */
struct IrcLine {
    std::string source;            // the server, or the user as nick!login@host
    std::string nick, login, host; // of a user; the nick is the whole source otherwise
    std::string command;           // in upper case
    std::vector<std::string> params;

    explicit IrcLine(const std::string &line);
    /** Empty when there are fewer. */
    const std::string &param(size_t index) const;
    const std::string &last() const { return params.empty() ? param(0) : params.back(); }
    bool is(const std::string &name, size_t leastParams = 0) const {
        return command == name && params.size() >= leastParams;
    }
};

enum class SaslMechanism { Plain, External, ScramSha256, ScramSha512 };
std::string nameOf(SaslMechanism mechanism);
std::optional<SaslMechanism> saslMechanismNamed(const std::string &name); // in any case
bool isScram(SaslMechanism mechanism);

/** The side of the client in SCRAM (RFC 5802), for names and passwords in ASCII. */
class Scram {
public:
    static constexpr int LEAST_ITERATIONS = 4096, MOST_ITERATIONS = 1000000;

    Scram(SaslMechanism mechanism, const std::string &user, std::string password, std::string nonce = newNonce());
    static bool supports(const std::string &text);

    std::string first() const { return "n,," + _first; }
    /** Both throw std::runtime_error when the server is wrong. */
    std::string final(const std::string &challenge);
    void verify(const std::string &result) const;

private:
    static std::string newNonce();
    std::string hmac(const std::string &key, const std::string &text) const;

    const bool _is512;
    const std::string _password, _nonce, _first;
    std::string _serverSignature;
};

/** The login with SASL, from CAP LS to CAP END, before the server knows the bot. */
class Sasl {
public:
    static constexpr int TIMEOUT_MILLIS = 30000;

    Sasl(SaslMechanism mechanism, std::string user, std::string password, bool isRequired);

    /** What to send, one line each; empty when there is nothing. */
    using Lines = std::vector<std::string>;
    Lines start();
    /** Nothing when the line is not for SASL. */
    std::optional<Lines> handle(const IrcLine &line);
    Lines timedOut();
    /** The connection has ended meanwhile: there was no login, whether SASL is required or not. */
    void giveUp(const std::string &problem);

    bool isPending() const { return _state < Succeeded; }
    bool isAuthenticated() const { return _state == Succeeded; }
    /** It failed, but it is required. */
    bool isAborted() const { return _state == Aborted; }
    const std::string &problem() const { return _problem; }

private:
    enum State { Capabilities, Request, Mechanism, Challenge, Signature, Result, Succeeded, Failed, Aborted };

    Lines handleCapabilities(const IrcLine &line);
    Lines handleData(const std::string &chunk);
    Lines answer(const std::string &data) const;
    Lines succeed(const std::string &code);
    Lines fail(const std::string &problem, bool endsCapabilities = true);
    Lines failExchange(const std::string &problem);

    const SaslMechanism _mechanism;
    const std::string _user, _password;
    const bool _isRequired;
    State _state = Capabilities;
    std::string _offered, _received, _problem;
    std::unique_ptr<Scram> _scram;
};

} // namespace drftpd
