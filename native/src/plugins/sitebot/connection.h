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

#include "botconfig.h"
#include "irctext.h"

#include <atomic>
#include <deque>
#include <memory>
#include <optional>
#include <string>
#include <vector>

namespace drftpd {

/** SASL did not work, and there is no login without it. */
struct SaslError : NetError {
    using NetError::NetError;
};
/** The same, but without the certificate and SASL the server may let the bot in. */
struct ClientCertificateError : SaslError {
    using SaslError::SaslError;
};

/** A connection to an IRC server. One thread uses it; everything throws NetError when the connection has ended. */
class IrcConnection {
public:
    /** Connects. Once stop is set, everything ends. */
    IrcConnection(const BotConfig &config, const IrcServer &server, const Properties &masterConfig, bool withSasl,
                  const std::atomic<bool> &stop);

    /** Until the server knows the bot. The lines that came meanwhile are for the bot to handle. */
    std::vector<IrcLine> login();
    std::string nick, mask; // after the login: what the server calls the bot, and nick!login@host

    void send(const std::string &line);
    /** Nothing when there was no line in time, or when something was written to the other descriptor. */
    std::optional<IrcLine> read(int timeoutMillis, int otherFd = -1);
    /** Sends QUIT and closes the connection. */
    void quit(const std::string &message);

private:
    IrcLine readForLogin(Sasl *sasl);
    void handleSasl(Sasl &sasl, const Sasl::Lines &answer);

    const BotConfig &_config;
    const IrcServer &_server;
    const bool _usesSasl;
    const Charset _charset;
    const std::atomic<bool> &_stop;
    std::unique_ptr<DataStream> _stream;
    std::string _input;
    std::deque<std::string> _lines;
};

} // namespace drftpd
