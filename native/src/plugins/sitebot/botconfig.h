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

#include "net.h"
#include "permissions.h"
#include "fish.h"
#include "sasl.h"

#include <memory>
#include <optional>
#include <string>
#include <vector>

namespace drftpd {

/** server.N in irc.conf. */
struct IrcServer {
    enum class Trust { Plain, Verified, Pinned, Unverified }; // Plain: no TLS

    int number = 0;
    std::string host, password;
    int port = 0;
    bool usesTls = true, hasSaslRequired = false, takesSaslInClear = false, takesSaslUnverified = false;
    std::optional<bool> verify;       // empty when it is not set
    std::string fingerprint;          // of the only certificate to trust, as it was written
    std::string saslUser, saslPassword, saslMechanism, certificate;
    std::vector<std::string> authorities; // files with certificates

    static IrcServer read(const Properties &config, int number);

    std::string name() const { return "server." + std::to_string(number) + " (" + host + ":" + std::to_string(port) + ")"; }
    std::string key() const { return "server." + std::to_string(number); }
    Trust trust() const;
    bool hasCredentials() const { return !saslUser.empty() && !saslPassword.empty(); }
    bool usesSasl() const;
    /** Plain when the name is not known. */
    SaslMechanism mechanism() const { return saslMechanismNamed(saslMechanism).value_or(SaslMechanism::Plain); }
    /** Why SASL can not be used as it is set up, or empty. */
    std::string saslProblem() const;
    /** The TLS settings, without the certificate when the server did not want it. */
    std::shared_ptr<TlsContext> tls(const Properties &masterConfig, bool withCertificate) const;
};

struct IrcChannel {
    std::string name, key; // for JOIN
    std::string blowfishKey;
    FishKey::Mode mode = FishKey::Cbc;
    Permission permission; // who gets an invite and the Blowfish key
};

/** irc.conf of one bot. */
struct BotConfig {
    /** Throws std::runtime_error. */
    explicit BotConfig(const Properties &config);
    /** What is not safe or has no effect. */
    std::vector<std::string> warnings() const;
    const IrcChannel *channel(const std::string &name) const;

    std::string botName, nick, user, realName, modes, bindHost, charset;
    bool takesOtherNick;
    std::vector<IrcServer> servers;
    std::vector<IrcChannel> channels;
    std::vector<std::string> connectCommands;
    int64_t connectDelay, sendDelay; // milliseconds
    size_t longestLine;

    struct {
        bool isOn, registers, joinsGroup;
        std::string nick, password, email;
        int64_t delay;
    } nickserv;
    std::vector<std::string> chanservInvites;

    std::string version, finger;
    bool answersCtcp, joinsWhenInvited;
    std::string trigger;
    size_t mostCommands;
    bool queuesCommands; // else a command is refused when too many run

    bool usesBlowfish, takesEcb;       // takesEcb: lines with ECB for a key with CBC
    bool exchangesKeys, offersCbc, offersEcb;
    enum { Ignore, Kick, Ban } punishment; // for lines without encryption
    std::string punishReason;
};

} // namespace drftpd
