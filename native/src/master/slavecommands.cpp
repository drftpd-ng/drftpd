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
#include "master.h"

#include <algorithm>

/** The SITE commands for the slaves. */
namespace drftpd {

namespace {

std::string lower(std::string text) {
    std::transform(text.begin(), text.end(), text.begin(), [](unsigned char c) { return char(tolower(c)); });
    return text;
}

std::string percent(int64_t part, int64_t total) {
    return total == 0 ? "n/a" : std::to_string(int64_t(double(part) * 100 / double(total))) + "%";
}

Values statusValues(Master &master, const SlaveStatus &s) {
    return {{"disktotal", formatBytes(s.total)}, {"diskfree", formatBytes(s.free)},
            {"diskused", formatBytes(s.total - s.free)}, {"diskfreepercent", percent(s.free, s.total)},
            {"diskusedpercent", percent(s.total - s.free, s.total)},
            {"slavesonline", std::to_string(master.slaves.available().size())},
            {"slavestotal", std::to_string(master.slaves.all().size())},
            {"xfers", std::to_string(s.uploads + s.downloads)}, {"xfersup", std::to_string(s.uploads)},
            {"xfersdn", std::to_string(s.downloads)}, {"xfersdown", std::to_string(s.downloads)},
            {"throughput", formatBytes(s.uploadSpeed + s.downloadSpeed) + "/s"},
            {"throughputup", formatBytes(s.uploadSpeed) + "/s"},
            {"throughputdown", formatBytes(s.downloadSpeed) + "/s"}};
}

std::string queues(Call &call, const Slave &slave) {
    return call.session.text("slave.queues", {{"slavename", slave.name()},
            {"renamesize", std::to_string(slave.renameQueueSize())},
            {"remergesize", std::to_string(slave.remergeQueueSize())}, {"remergecrcsize", "0"}});
}

void addStatus(Call &call, Reply &reply, const Slave &slave, bool more) {
    std::optional<Address> address = slave.passiveAddress(AF_INET);
    address = address ? address : slave.passiveAddress(AF_INET6);
    if (more) {
        reply.add(slave.name() + (address ? ":address=[" + address->text() + "]version=[" + slave.version()
                + "]runtime=[" + slave.runtime() + "]tls=[" + slave.tlsText() + "]" : ":offline"));
    }
    Values values{{"slavename", slave.name()}, {"slaveversion", slave.version()}, {"slavejava", slave.runtime()},
            {"slaveip", address ? address->text() : "OFFLINE"}};
    std::optional<SlaveStatus> status = slave.status();
    if (!slave.isOnline()) {
        reply.add(call.session.text("slave.offline", values));
    } else if (!slave.isAvailable() || !status) {
        reply.add(call.session.text("slave.remerging", values));
    } else {
        values.merge(statusValues(call.master, *status));
        values["status"] = slave.isRemerging() ? "REMERGING" : "ONLINE";
        reply.add(call.session.text("slave.online", values));
    }
}

/** The slaves whose names start with the argument, or with default.slave.output. */
std::vector<SlavePtr> chosen(Call &call, bool more) {
    std::string start = lower(call.argument.empty() || more ? call.master.config()->get("default.slave.output", "all")
                                                            : call.argument);
    std::vector<SlavePtr> slaves = call.master.slaves.all();
    std::erase_if(slaves, [&](const SlavePtr &s) { return start != "all" && lower(s->name()).rfind(start, 0) != 0; });
    return slaves;
}

Reply slaves(Call &call) {
    bool more = equalsIgnoreCase(call.argument, "more");
    Reply reply(200, "OK, " + std::to_string(call.master.slaves.all().size()) + " slaves listed.");
    for (const SlavePtr &slave : chosen(call, more)) {
        addStatus(call, reply, *slave, more);
    }
    return reply.lines.empty() ? reply.add(call.session.text("slave.none")) : reply;
}

Reply oneSlave(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    std::string option = words.size() > 1 ? lower(words[1]) : "";
    SlavePtr slave = call.master.slaves.find(words[0]);
    Reply reply = replies::ok();
    if (!slave) {
        return reply.add(call.session.text("slave.notfound", {{"slavename", words[0]}}));
    }
    if (words.size() > 2 || (!option.empty() && option != "more" && option != "queues")) {
        throw ImproperUsage();
    }
    if (option == "queues") {
        return reply.add(queues(call, *slave));
    }
    addStatus(call, reply, *slave, option == "more");
    return reply;
}

Reply showSettings(Call &call, const Slave &slave) {
    Session &session = call.session;
    Reply reply = replies::ok();
    Values values{{"slavename", slave.name()}};
    std::string masks;
    for (const HostMask &mask : slave.masks()) {
        masks += (masks.empty() ? "" : "  ") + mask.text();
    }
    if (!masks.empty()) {
        values["masks"] = masks;
        reply.add(session.text("slave.masks", values));
    }
    reply.add(session.text("slave.data.header", values));
    for (const auto &[key, value] : slave.properties()) {
        values["key"] = key;
        values["value"] = value;
        reply.add(session.text("slave.data", values));
    }
    if (std::optional<Address> address = slave.passiveAddress(AF_INET)) {
        values["slaveip"] = address->text();
        values["slaveipsource"] = slave.passiveAddressSource();
        reply.add(session.text("slave.pasvaddr", values));
    }
    if (std::optional<Address> address = slave.passiveAddress(AF_INET6);
            address && !slave.property("pasv_addr6").empty()) {
        values["slaveip6"] = address->text();
        reply.add(session.text("slave.pasvaddr6", values));
    }
    return reply;
}

Reply set(Call &call, Slave &slave, std::string key, std::string value) {
    Reply reply = replies::ok();
    bool isPin = equalsIgnoreCase(key, "fingerprint");
    if (isPin) {
        key = "fingerprint";
        std::string canonical = canonicalFingerprint(value);
        if (canonical.empty()) {
            return reply.add("Invalid fingerprint " + value + ": expected SHA256: followed by 64 hex characters "
                    "(colons allowed), as logged by the master when the slave connects");
        }
        value = "SHA256:" + canonical;
    } else if (equalsIgnoreCase(key, "pasv_addr6")) {
        key = "pasv_addr6";
        std::optional<Address> address = Address::parse(value);
        if (!address || !address->isV6()) {
            return reply.add("Invalid pasv_addr6 " + value + ": expected an IPv6 address, such as 2001:db8::5");
        }
        if (address->isWildcard() || address->inNetwork("::1/128") || address->inNetwork("fe80::/10")
                || address->inNetwork("ff00::/8")) {
            return reply.add("Invalid pasv_addr6 " + value + ": it can't be reached by a client, expected an IPv6 "
                    "address such as 2001:db8::5");
        }
        value = address->text();
    }
    slave.setProperty(key, value);
    reply.add(call.session.text("slave.set.success", {{"slavename", slave.name()}, {"key", key}, {"value", value}}));
    if (isPin && slave.isOnline()) {
        std::string actual = canonicalFingerprint(slave.fingerprint());
        if ("SHA256:" + actual == value) {
            reply.add("Slave " + slave.name()
                    + " is online and its current certificate matches the pinned fingerprint");
        } else {
            std::string why = actual.empty() ? "has no client certificate" : "uses another certificate";
            slave.setOffline("its connection " + why);
            reply.add("Slave " + slave.name() + " was disconnected: its current connection " + why
                    + ". It will only be accepted again with the pinned certificate");
        }
    }
    return reply;
}

Reply slaveSettings(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    SlavePtr slave = call.master.slaves.find(words[0]);
    Values values{{"slavename", words[0]}};
    auto text = [&](const std::string &key) { return call.session.text(key, values); };
    if (!slave) {
        return replies::ok().add(text("slave.notfound"));
    }
    if (words.size() == 1) {
        return showSettings(call, *slave);
    }
    std::string command = lower(words[1]), first = words.size() > 2 ? words[2] : "";
    if (command == "set" && words.size() == 4) {
        return set(call, *slave, first, words[3]);
    }
    if (command == "unset" && words.size() == 3) {
        values["key"] = first;
        values["value"] = slave->property(first);
        return replies::ok().add(text(slave->removeProperty(first) ? "slave.unset.success" : "slave.unset.failure"));
    }
    if ((command == "addmask" || command == "delmask") && words.size() == 3) {
        HostMask mask = HostMask::parse(first);
        values["mask"] = first;
        if (command == "delmask") {
            return slave->removeMask(mask) ? Reply(200, text("slave.delmask.success"))
                                           : Reply(501, text("slave.delmask.failed"));
        }
        return slave->addMask(mask) ? replies::ok().add(text("slave.addmask.success"))
                                    : Reply(501, text("slave.addmask.dupe"));
    }
    if (command == "shutdown") {
        slave->shutdown();
        return replies::ok();
    }
    if (command == "queues") {
        return replies::ok().add(queues(call, *slave));
    }
    throw ImproperUsage();
}

Reply addSlave(Call &call) {
    std::string name = call.required();
    if (call.words().size() != 1) {
        throw ImproperUsage();
    }
    Values values{{"slavename", name}};
    if (call.master.slaves.find(name)) {
        return {501, call.session.text("addslave.exists", values)};
    }
    try {
        call.master.slaves.create(name);
    } catch (const std::invalid_argument &e) {
        return {501, e.what()};
    }
    return replies::ok().add(call.session.text("addslave.success", values));
}

Reply deleteSlave(Call &call) {
    call.required();
    Values values{{"slavename", call.words()[0]}};
    SlavePtr slave = call.master.slaves.find(call.words()[0]);
    if (!slave) {
        return replies::ok().add(call.session.text("delslave.notfound", values));
    }
    call.master.slaves.remove(slave->name());
    return replies::ok().add(call.session.text("delslave.success", values));
}

Reply kick(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    SlavePtr slave = call.master.slaves.find(call.argument);
    if (!slave || !slave->isOnline()) {
        return {200, slave ? "Slave is already offline" : "No such slave"};
    }
    slave->setOffline("Slave kicked by " + call.user);
    return replies::ok();
}

Reply remerge(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    SlavePtr slave = call.master.slaves.find(call.argument);
    if (!slave) {
        return {200, "No such slave"};
    }
    if (!slave->isAvailable()) {
        return {200, "Slave is still merging from initial connect"};
    }
    if (slave->isRemerging()) {
        return {200, "Slave is still remerging by a previous remerge command"};
    }
    try {
        slave->remerge(call.session.directory());
    } catch (const std::runtime_error &e) {
        return {200, std::string("Remerge stopped: ") + e.what()};
    }
    return replies::ok();
}

Reply remergeQueue(Call &call) {
    Reply reply = replies::ok();
    for (const SlavePtr &slave : chosen(call, false)) {
        reply.add(!slave->isOnline() ? slave->name() + " is offline"
                : !slave->isRemerging() ? slave->name() + " is online and not remerging" : queues(call, *slave));
    }
    return reply;
}

Reply diskFree(Call &call) {
    if (!call.argument.empty()) {
        throw ImproperUsage();
    }
    return replies::ok().add(call.session.text("diskfree", statusValues(call.master, call.master.slaves.status())));
}

/** Which scores the slaves would get for a transfer. */
Reply slaveSelect(Call &call) {
    call.required();
    std::vector<std::string> words = call.words();
    std::string type = lower(words[0]);
    if (words.size() < 2 || words[1][0] != '/' || (type != "up" && type != "down" && type != "jobup"
            && type != "jobdown")) {
        throw ImproperUsage();
    }
    std::vector<SlavePtr> online = call.master.slaves.available();
    if (online.empty()) {
        return replies::noSlave();
    }
    Direction direction = type == "up" || type == "jobup" ? Direction::Upload : Direction::Download;
    Reply reply(200, "End of slave selection");
    for (const Candidate &c : call.master.selection(type)->rate(online, {direction, words[1]}, call.master.vfs)) {
        reply.add(c.name + "=" + std::to_string(c.score));
    }
    return reply;
}

} // namespace

void addSlaveCommands(Commands &commands) {
    const std::pair<const char *, Reply (*)(Call &)> all[] = {{"SITE_SLAVES", slaves}, {"Slave", oneSlave},
            {"SITE_SLAVE", slaveSettings}, {"SITE_ADDSLAVE", addSlave}, {"SITE_DELSLAVE", deleteSlave},
            {"SITE_KICKSLAVE", kick}, {"SITE_REMERGE", remerge}, {"Remergequeue", remergeQueue},
            {"Diskfree", diskFree}, {"SITE_SLAVESELECT", slaveSelect}};
    for (const auto &[name, command] : all) {
        commands.add(std::string("SlaveManagement.do") + name, command);
    }
}

} // namespace drftpd
