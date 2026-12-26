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
#include "doctor.h"

#include "master.h"

#include <algorithm>
#include <filesystem>

namespace drftpd {

namespace {

using Findings = std::vector<Finding>;

// ---- the configuration ----

void checkCommands(const Commands &commands, const std::string &directory, Findings &findings) {
    CommandBlocks blocks;
    try {
        blocks = loadCommandBlocks(configPath(directory));
    } catch (const std::exception &e) {
        findings.push_back({Finding::Fail, "commands", directory + " can't be read: " + e.what()});
        return;
    }
    size_t before = findings.size();
    for (const auto &[name, block] : blocks) {
        const std::string what = "'" + name + "' in " + directory + ": ";
        if (std::string problem = Commands::problemOf(block); !problem.empty()) {
            findings.push_back({Finding::Fail, "commands", what + problem + ", the commands can't be loaded without it"});
        } else if (!commands.isAvailable(block)) {
            findings.push_back({Finding::Warn, "commands", what + "neither this version of the master nor a plugin that "
                    "is on has this command"});
        }
    }
    if (findings.size() == before) {
        findings.push_back({Finding::Ok, "commands", std::to_string(blocks.size()) + " definitions in " + directory});
    }
}

Finding checkHost(const std::string &check, const std::string &what, const std::string &host) {
    try {
        std::string address = Address::resolve(host).text();
        return {Finding::Ok, check, what + ": " + host + (address == host ? "" : " (" + address + ")")};
    } catch (const NetError &) {
        return {Finding::Fail, check, what + ": '" + host + "' can't be resolved"};
    }
}

void checkNetwork(const Master &master, Findings &findings) {
    auto config = master.config();
    BindAddresses all, own;
    for (const std::string key : {"master.ip", "master.slave.ip", "master.data.ip"}) {
        bool isRole = key != "master.ip";
        if (isRole && trim(config->get(key, "")).empty()) {
            continue; // the same as master.ip
        }
        try {
            BindAddresses addresses = isRole ? BindAddresses::resolveRole(*config, key, own) : BindAddresses::resolve(*config, key);
            addresses.checkBindable();
            findings.push_back({Finding::Ok, "network", key + ": " + addresses.text()});
            own = isRole ? own : addresses;
        } catch (const std::exception &e) {
            findings.push_back({Finding::Fail, "network", std::string("the next start of the master would fail: ") + e.what()});
        }
    }
    for (const std::string &key : master.settingsForRestart()) {
        findings.push_back({Finding::Warn, "network", key + " changed in master.conf since the master started, it is only "
                "used after a restart"});
    }
    if (std::string address = master.permissions()->pasvAddress; !address.empty()) {
        findings.push_back(checkHost("network", "pasv_addr in perms.conf", address));
    }
}

void checkCertificate(const std::string &usedFor, const std::string &path,
                      const std::function<CertificateValidity()> &read, Findings &findings) {
    try {
        findings.push_back(checkValidity("certificate for " + usedFor + " (" + path + ")", read(), nowMillis()));
    } catch (const std::exception &e) {
        findings.push_back({Finding::Fail, "tls", "certificate for " + usedFor + " can't be read: " + e.what()});
    }
}

void checkTls(const Master &master, Findings &findings) {
    if (!master.controlTls) {
        findings.push_back({Finding::Fail, "tls", "TLS for FTP clients is off, it could not be set up at the start (see "
                "\"No TLS for FTP clients\" in the log)"});
    }
    auto config = master.config();
    auto keystore = [&](const std::string &usedFor, const std::string &path, const std::string &passwordKey,
                        const std::string &password) {
        checkCertificate(usedFor, path, [&] {
            return validityInKeystore(path, config->get(passwordKey, password), passwordKey);
        }, findings);
    };
    std::string path = trim(config->get("ssl.keystore.path", ""));
    keystore("FTP clients", path.empty() ? "config/drftpd.key" : path, "ssl.keystore.password", "drftpd");
    const std::string prefix = "slavemanager.ssl.";
    if (path = trim(config->get(prefix + "keystore.path", "")); !path.empty()) {
        keystore("slaves", path, prefix + "keystore.password", "");
    } else if (path = trim(config->get(prefix + "certificate", "")); !path.empty()) {
        checkCertificate("slaves", path, [&] { return validityInPem(path); }, findings);
    }
}

void checkConfiguration(const Master &master, Findings &findings) {
    checkCommands(master.commands, "commands/ftp", findings);
    if (std::filesystem::is_directory(configPath("commands/irc"))) {
        checkCommands(master.commands, "commands/irc", findings);
    }
    checkNetwork(master, findings);
    checkTls(master, findings);
}

// ---- the slaves and the files ----

Finding stateOf(const Slave &slave) {
    std::optional<SlaveStatus> status = slave.status();
    if (!status) {
        return {Finding::Fail, "slaves", slave.name() + " is offline"};
    }
    if (!slave.isAvailable()) {
        return {Finding::Warn, "slaves", slave.name() + " is online but not used for transfers yet"
                + (slave.isRemerging() ? ", its remerge is running" : "")};
    }
    if (status->total <= 0) {
        return {Finding::Fail, "slaves", slave.name() + " reports no disk space, are its roots mounted?"};
    }
    if (status->free <= 0) {
        return {Finding::Warn, "slaves", slave.name() + " is full"};
    }
    return {Finding::Ok, "slaves", slave.name() + " is online, " + formatBytes(status->free) + " free of "
            + formatBytes(status->total)};
}

/** Whether clients can reach what they are told to connect to. */
std::optional<Finding> checkPassiveAddress(const Slave &slave) {
    if (std::string configured = trim(slave.property("pasv_addr")); !configured.empty()) {
        Finding found = checkHost("slaves", slave.name() + " pasv_addr", configured);
        return found.level == Finding::Ok ? std::nullopt : std::optional(found);
    }
    std::optional<Address> address = slave.passiveAddress(AF_INET);
    address = address ? address : slave.passiveAddress(AF_INET6);
    const char *kind = address ? nonPublicKind(*address) : nullptr;
    if (!kind) {
        return std::nullopt;
    }
    return Finding{Finding::Warn, "slaves", slave.name() + " has no pasv_addr, clients are given " + address->text() + " ("
            + kind + "). If they can't reach it: SITE SLAVE " + slave.name() + " SET pasv_addr <address>, else set it to "
            + address->text() + " to silence this"};
}

void checkSlaves(const Master &master, Findings &findings) {
    std::vector<SlavePtr> slaves = master.slaves.all();
    if (slaves.empty()) {
        findings.push_back({Finding::Warn, "slaves", "no slave is defined, add one with SITE ADDSLAVE"});
    }
    for (const SlavePtr &slave : slaves) {
        findings.push_back(stateOf(*slave));
        if (std::optional<Finding> address = checkPassiveAddress(*slave)) {
            findings.push_back(*address);
        }
    }
}

void checkFiles(Master &master, Findings &findings) {
    auto [count, isComplete] = master.vfs.entryCount();
    findings.push_back({isComplete ? Finding::Ok : Finding::Warn, "files", std::to_string(count) + " entries"
            + (isComplete ? "" : ", searches may miss some: the master is still reading the rest")});
}

Reply doctor(Call &call) {
    const std::string scope = lowerCase(trim(call.argument));
    if (!scope.empty() && scope != "all" && scope != "config" && scope != "slaves") {
        throw ImproperUsage();
    }
    const bool checksAll = scope.empty() || scope == "all";
    Findings findings;
    if (checksAll || scope == "config") {
        checkConfiguration(call.master, findings);
    }
    if (checksAll || scope == "slaves") {
        checkSlaves(call.master, findings);
    }
    if (checksAll) {
        checkFiles(call.master, findings);
    }
    Reply reply = replies::ok();
    int counts[3] = {};
    for (const Finding &finding : findings) {
        reply.add(finding.line());
        counts[finding.level]++;
    }
    return reply.add(std::to_string(counts[Finding::Ok]) + " OK, " + std::to_string(counts[Finding::Warn]) + " WARN, "
            + std::to_string(counts[Finding::Fail]) + " FAIL");
}

} // namespace

std::string Finding::line() const {
    std::string text = (level == Ok ? "OK   " : level == Warn ? "WARN " : "FAIL ") + check + ": " + message;
    std::replace_if(text.begin(), text.end(), [](unsigned char c) { return c < ' ' || c == 127; }, ' ');
    return text;
}

Finding checkValidity(const std::string &what, const CertificateValidity &validity, int64_t now) {
    constexpr int64_t SOON = int64_t(30) * 24 * 60 * 60 * 1000;
    auto day = [](int64_t time) { return formatTime(time, "%Y-%m-%d", true); };
    if (now < validity.from) {
        return {Finding::Fail, "tls", what + " is only valid from " + day(validity.from) + ", is the clock right?"};
    }
    if (now >= validity.until) {
        return {Finding::Fail, "tls", what + " expired on " + day(validity.until)};
    }
    return now + SOON >= validity.until ? Finding{Finding::Warn, "tls", what + " expires on " + day(validity.until)}
                                        : Finding{Finding::Ok, "tls", what + " is valid until " + day(validity.until)};
}

void addDoctorCommands(Commands &commands) {
    commands.add("Doctor.doSITE_DOCTOR", doctor);
}

} // namespace drftpd
