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
#include "botconfig.h"

#include "text.h"

#include <algorithm>
#include <filesystem>

namespace drftpd {

IrcServer IrcServer::read(const Properties &config, int number) {
    IrcServer server;
    server.number = number;
    const std::string start = server.key() + ".";
    auto get = [&](const std::string &key) { return trim(config.get(start + key, "")); };
    server.host = get("host");
    server.port = int(parseLong(trim(config.require(start + "port"))));
    server.password = config.get(start + "password", "");
    server.usesTls = config.isTrue(start + "use_ssl", true);
    server.saslMechanism = get("sasl.mechanism");
    server.saslUser = get("sasl.username");
    server.saslPassword = config.get(start + "sasl.password", "");
    server.hasSaslRequired = config.isTrue(start + "sasl.required", false);
    server.takesSaslInClear = config.isTrue(start + "sasl.allow_plaintext", false);
    server.takesSaslUnverified = config.isTrue(start + "sasl.allow_insecure_tls", false);
    server.fingerprint = get("ssl.fingerprint");
    server.certificate = get("ssl.client_cert");
    if (std::string verify = get("ssl.verify"); !verify.empty()) {
        if (!equalsIgnoreCase(verify, "true") && !equalsIgnoreCase(verify, "false")) {
            logWarn(start + "ssl.verify is '" + verify + "', expected true or false: verifying the certificate");
        }
        server.verify = !equalsIgnoreCase(verify, "false");
    }
    return server;
}

bool IrcServer::usesSasl() const {
    // with a certificate and nothing else the mechanism was forgotten: saslProblem() tells it
    return hasCredentials() || !saslMechanism.empty() || (hasSaslRequired && !certificate.empty());
}

IrcServer::Trust IrcServer::trust() const {
    if (!usesTls) {
        return Trust::Plain;
    }
    if (!fingerprint.empty()) {
        return Trust::Pinned;
    }
    bool verifies = usesSasl() ? !takesSaslUnverified || verify.value_or(false) : verify.value_or(true);
    return verifies ? Trust::Verified : Trust::Unverified;
}

std::string IrcServer::saslProblem() const {
    if (!usesSasl()) {
        return "";
    }
    if (saslMechanism.empty() && !hasCredentials()) {
        return "ssl.client_cert is set without sasl.mechanism=EXTERNAL";
    }
    if (!saslMechanism.empty() && !saslMechanismNamed(saslMechanism)) {
        return "sasl.mechanism=" + saslMechanism + " is not valid (use PLAIN, EXTERNAL, SCRAM-SHA-256 or SCRAM-SHA-512)";
    }
    if (mechanism() == SaslMechanism::External) {
        return !usesTls ? "sasl.mechanism=EXTERNAL needs use_ssl=true"
                : certificate.empty() ? "sasl.mechanism=EXTERNAL needs ssl.client_cert" : "";
    }
    if (!hasCredentials()) {
        return "sasl.mechanism=" + nameOf(mechanism()) + " needs sasl.username and sasl.password";
    }
    if (!usesTls && !takesSaslInClear) {
        return "use_ssl=false: no login without TLS (set use_ssl=true, or sasl.allow_plaintext=true)";
    }
    if (isScram(mechanism()) && (!Scram::supports(saslUser) || !Scram::supports(saslPassword))) {
        return "sasl.username or sasl.password has characters other than printable ASCII, which "
                + nameOf(mechanism()) + " does not support here";
    }
    return "";
}

std::shared_ptr<TlsContext> IrcServer::tls(const Properties &masterConfig, bool withCertificate) const {
    if (trust() == Trust::Plain) {
        return nullptr;
    }
    TlsContext::IrcSettings settings;
    settings.host = host;
    settings.verifies = trust() == Trust::Verified;
    settings.authorities = authorities;
    if (trust() == Trust::Pinned) {
        settings.pin = canonicalFingerprint(fingerprint);
    }
    settings.certificate = withCertificate ? certificate : "";
    return TlsContext::forIrc(masterConfig, settings);
}

BotConfig::BotConfig(const Properties &config) {
    auto get = [&](const std::string &key) { return trim(config.get(key, "")); };
    auto isTrue = [&](const std::string &key, bool fallback) { return config.isTrue(key, fallback); };
    auto number = [&](const std::string &key, int64_t fallback) {
        std::string text = get(key);
        try {
            return text.empty() ? fallback : std::max<int64_t>(0, parseLong(text));
        } catch (const std::invalid_argument &) {
            throw std::runtime_error(key + " in irc.conf is not a number: " + text);
        }
    };
    botName = get("bot.name");
    nick = get("nick");
    user = get("user");
    realName = get("name");
    if (botName.empty() || nick.empty() || user.empty()) {
        throw std::runtime_error("irc.conf needs bot.name, nick and user");
    }
    if (botName.find('|') != std::string::npos) {
        throw std::runtime_error("bot.name in irc.conf can not have a |");
    }
    modes = get("nick.usermodes");
    takesOtherNick = isTrue("nick.auto", true);
    bindHost = get("bind.host");
    charset = get("charset");

    std::vector<std::string> authorities;
    if (isTrue("ssl.strictTrust", false)) {
        std::error_code error;
        for (const auto &file : std::filesystem::directory_iterator(configPath("plugins/irc/certs"), error)) {
            if (file.is_regular_file()) {
                authorities.push_back(file.path().string());
            }
        }
        std::sort(authorities.begin(), authorities.end());
        if (error) {
            logWarn("ssl.strictTrust=true, but config/plugins/irc/certs can not be read: " + error.message());
        }
    }
    for (int i = 1; config.find("server." + std::to_string(i) + ".host"); i++) {
        servers.push_back(IrcServer::read(config, i));
        servers.back().authorities = authorities;
    }
    if (servers.empty()) {
        throw std::runtime_error("irc.conf has no server.1.host");
    }
    connectDelay = number("connect.delay", 30) * 1000;
    connectCommands = config.list("connected.command");
    sendDelay = number("message.sendDelay", 300);
    longestLine = size_t(std::max<int64_t>(64, number("line.length.max", 512)));

    nickserv.isOn = isTrue("services.nickserv.enable", false);
    nickserv.registers = isTrue("services.nickserv.register.new", false);
    nickserv.joinsGroup = isTrue("services.nickserv.register.joingroup", false);
    nickserv.nick = get("services.nickserv.register.nick");
    nickserv.password = get("services.nickserv.register.password");
    nickserv.email = get("services.nickserv.register.email");
    nickserv.delay = number("services.nickserv.delayafter", 0);
    if (isTrue("services.chanserv.enable", false)) {
        chanservInvites = config.list("services.chanserv.invite");
    }

    version = get("ctcp.version");
    finger = get("ctcp.finger");
    std::string reply = get("ctcp.reply");
    answersCtcp = reply.empty() || equalsIgnoreCase(reply, "true");
    if (!answersCtcp && !equalsIgnoreCase(reply, "false")) {
        logWarn("ctcp.reply is '" + reply + "', expected true or false: not answering CTCP requests");
    }
    trigger = config.get("command.trigger", "!");
    if (trigger.empty()) {
        throw std::runtime_error("command.trigger in irc.conf is empty");
    }
    mostCommands = size_t(std::clamp<int64_t>(number("commands.max", 5), 1, 1000));
    std::string full = config.get("commands.full", "queue");
    queuesCommands = equalsIgnoreCase(trim(full), "queue");
    if (!queuesCommands && !equalsIgnoreCase(trim(full), "block")) {
        throw std::runtime_error("commands.full in irc.conf is '" + full + "', expected queue or block");
    }

    usesBlowfish = isTrue("blowfish.enable", true);
    takesEcb = isTrue("blowfish.ecb.fallback", false);
    exchangesKeys = isTrue("blowfish.dh1080.enable", true);
    offersCbc = isTrue("blowfish.dh1080.cbc", true);
    offersEcb = isTrue("blowfish.dh1080.ecb", false);
    std::string action = get("blowfish.unencrypted.action");
    punishment = !isTrue("blowfish.unencrypted.punish", false) ? Ignore
            : equalsIgnoreCase(action, "ban") ? Ban : equalsIgnoreCase(action, "kick") ? Kick : Ignore;
    punishReason = get("blowfish.unencrypted.reason");

    joinsWhenInvited = isTrue("channel.autojoin", true);
    for (int i = 1;; i++) {
        const std::string start = "channel." + std::to_string(i);
        const std::string *name = config.find(start);
        if (!name) {
            break;
        }
        IrcChannel channel;
        channel.name = trim(*name);
        channel.key = get(start + ".chankey");
        channel.permission = Permission(config.get(start + ".perms", ""));
        channel.blowfishKey = config.get(start + ".blowkey", "");
        const std::string mode = trim(config.get(start + ".blowmode", "cbc"));
        channel.mode = modeNamed(mode).value_or(FishKey::Ecb);
        if (!modeNamed(mode)) {
            logWarn(start + ".blowmode is '" + mode + "', expected cbc or ecb: using ecb");
        }
        if (channel.blowfishKey.size() >= 4 && equalsIgnoreCase(channel.blowfishKey.substr(0, 4), "cbc:")) {
            channel.blowfishKey.erase(0, 4);
            channel.mode = FishKey::Cbc;
        }
        channels.push_back(channel);
    }
}

const IrcChannel *BotConfig::channel(const std::string &name) const {
    for (const IrcChannel &channel : channels) {
        if (equalsIgnoreCase(channel.name, name)) {
            return &channel;
        }
    }
    return nullptr;
}

std::vector<std::string> BotConfig::warnings() const {
    using Trust = IrcServer::Trust;
    std::vector<std::string> warnings;
    for (const IrcServer &server : servers) {
        const std::string key = server.key(), name = server.name();
        const Trust trust = server.trust();
        if (trust == Trust::Pinned && canonicalFingerprint(server.fingerprint).empty()) {
            warnings.push_back(key + ".ssl.fingerprint is not a SHA-256 fingerprint: the bot will refuse every "
                    "certificate of " + name);
        }
        if (trust == Trust::Pinned && !server.verify.value_or(true)) {
            warnings.push_back(key + ".ssl.verify=false has no effect, because " + key + ".ssl.fingerprint is set");
        }
        if (server.hasSaslRequired && !server.usesSasl()) {
            warnings.push_back(key + ".sasl.required=true has no effect without " + key + ".sasl.username and "
                    + key + ".sasl.password, or " + key + ".sasl.mechanism");
        }
        if (!server.certificate.empty() && server.mechanism() != SaslMechanism::External) {
            warnings.push_back(key + ".ssl.client_cert is only used with " + key + ".sasl.mechanism=EXTERNAL");
        }
        if (trust == Trust::Verified && server.usesSasl()) {
            if (!server.verify.value_or(true)) {
                warnings.push_back(key + ".ssl.verify=false has no effect with SASL (set " + key
                        + ".sasl.allow_insecure_tls=true as well to skip the verification)");
            } else if (server.takesSaslUnverified) {
                warnings.push_back(key + ".sasl.allow_insecure_tls=true has no effect, because " + key
                        + ".ssl.verify=true");
            }
        }
        if (trust == Trust::Verified || trust == Trust::Pinned) {
            continue;
        }
        if (trust == Trust::Unverified) {
            warnings.push_back("The TLS certificate of " + name + " is not verified: anyone able to intercept the "
                    "connection can impersonate this IRC server. Set " + key + ".ssl.fingerprint to trust only its own");
        }
        std::vector<std::string> secrets;
        if (!server.password.empty()) {
            secrets.push_back("the server password");
        }
        if (server.usesSasl() && server.saslProblem().empty() && server.mechanism() != SaslMechanism::External) {
            secrets.push_back(isScram(server.mechanism()) ? "a proof of the SASL password that allows guessing it"
                                                          : "the SASL password");
        }
        if (nickserv.isOn && !nickserv.password.empty()) {
            secrets.push_back("the NickServ password");
        }
        if (std::any_of(channels.begin(), channels.end(), [](const IrcChannel &c) { return !c.key.empty(); })) {
            secrets.push_back("channel keys");
        }
        if (!secrets.empty()) {
            warnings.push_back(join(secrets, ", ") + " would be sent to " + name + (trust == Trust::Plain
                    ? " in clear text. Set " + key + ".use_ssl=true"
                    : " over a connection whose certificate is not verified"));
        }
    }
    return warnings;
}

} // namespace drftpd
