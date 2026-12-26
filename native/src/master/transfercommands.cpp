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
#include <cerrno>

/** The data connections: which are agreed with the client, and the transfers of files. */
namespace drftpd {

namespace {

// ---- settings of the data connection ----

Reply pbsz(Call &call) {
    if (!call.session.isEncrypted()) {
        return {503, "Security exchange needs to be completed first"};
    }
    return call.argument.empty() ? replies::syntaxError() : call.argument == "0" ? replies::ok() : Reply(200, "PBSZ=0");
}

std::optional<Reply> checkEncrypted(Call &call) {
    if (!call.master.dataTls) {
        return Reply(500, "TLS not configured");
    }
    return call.session.isEncrypted() ? std::nullopt : std::optional(Reply(500, "You are not on a secure channel"));
}

Reply prot(Call &call) {
    if (std::optional<Reply> refusal = checkEncrypted(call)) {
        return *refusal;
    }
    bool isPrivate = equalsIgnoreCase(call.argument, "P");
    if (!isPrivate && !call.argument.empty() && !equalsIgnoreCase(call.argument, "C")) {
        return replies::syntaxError();
    }
    call.session.encryptData = isPrivate;
    return replies::ok();
}

/** Which side starts the TLS handshake of the data connection: needed for transfers between two sites. */
Reply sscn(Call &call) {
    if (std::optional<Reply> refusal = checkEncrypted(call)) {
        return *refusal;
    }
    if (!call.session.encryptData) {
        return {500, "SSCN only works for encrypted transfers"};
    }
    if (equalsIgnoreCase(call.argument, "ON") || equalsIgnoreCase(call.argument, "OFF")) {
        call.session.tlsClient = equalsIgnoreCase(call.argument, "ON");
    }
    return {200, std::string("SSCN:") + (call.session.tlsClient ? "CLIENT" : "SERVER") + " METHOD"};
}

Reply type(Call &call) {
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    char type = char(call.argument[0] & ~0x20);
    if (type != 'A' && type != 'I') {
        return replies::badParameter();
    }
    call.session.type = type;
    return replies::ok();
}

/** STRU and MODE, which have one good value each. */
Reply only(Call &call, const char *value) {
    return call.argument.empty() ? replies::syntaxError()
            : equalsIgnoreCase(call.argument, value) ? replies::ok() : replies::badParameter();
}

Reply rest(Call &call) {
    int64_t position = -1;
    try {
        position = parseLong(call.argument);
    } catch (const std::invalid_argument &) {
    }
    if (position < 0) {
        call.session.resetPlan();
        return replies::syntaxError();
    }
    call.session.plan.position = position;
    return {350, "Requested file action pending further information."};
}

Reply syst(Call &) {
    return {215, "UNIX system type."};
}

// ---- active mode ----

bool isPrivate(const Address &a) {
    if (a.isV6()) {
        return a.inNetwork("fc00::/7") || a.inNetwork("fe80::/10") || a.inNetwork("fec0::/10");
    }
    return a.inNetwork("10.0.0.0/8") || a.inNetwork("172.16.0.0/12") || a.inNetwork("192.168.0.0/16")
            || a.inNetwork("169.254.0.0/16");
}

Reply afterEpsvAll(const Call &call) {
    return {500, call.name + " not allowed after EPSV ALL"};
}

Reply setTarget(Call &call, const Address &address, uint16_t port) {
    const Address &client = call.session.address;
    if (isPrivate(address) && !isPrivate(client)) {
        call.session.resetPlan();
        return Reply(501).add("==YOU'RE BEHIND A NAT ROUTER==").add("Configure the firewall settings of your FTP client")
                .add("  to use your real IP: " + client.text()).add("And set up port forwarding in your router.")
                .add("Or you can just use a PRET capable client, see")
                .add("  https://github.com/drftpd-ng/drftpd/wiki for PRET capable clients");
    }
    TransferPlan &plan = call.session.plan;
    if (plan.transfer) {
        plan.transfer->abort("reset");
        plan.transfer = nullptr;
    }
    plan.slave = nullptr;
    plan.listener.reset();
    plan.mode = TransferPlan::Active;
    plan.target = {address, port};
    Reply reply = replies::ok();
    if (address.inNetwork(address.isV6() ? "::1/128" : "127.0.0.0/8")) {
        reply.add("Ok, but distributed transfers won't work with local addresses");
    }
    if (!(address == client)) {
        reply.add("FXP allowed. If you're not FXPing then set your IP to " + client.text()
                + " (usually in firewall settings)");
    }
    return reply;
}

int numberIn(const std::string &text, int most) {
    bool isNumber = !text.empty() && text.size() <= 5 && text.find_first_not_of("0123456789") == std::string::npos;
    int number = isNumber ? std::stoi(text) : -1;
    return number <= most ? number : -1;
}

Reply port(Call &call) {
    std::vector<int> n;
    for (const std::string &part : split(call.argument, ',')) {
        n.push_back(numberIn(trim(part), 255));
    }
    if (n.size() != 6 || std::count(n.begin(), n.end(), -1)) {
        return replies::syntaxError();
    }
    if (call.session.epsvAll) {
        return afterEpsvAll(call);
    }
    std::string address = std::to_string(n[0]) + "." + std::to_string(n[1]) + "." + std::to_string(n[2]) + "."
            + std::to_string(n[3]);
    return setTarget(call, *Address::parse(address), uint16_t(n[4] << 8 | n[5]));
}

/** |1|192.0.2.1|port| or |2|2001:db8::1|port| */
Reply eprt(Call &call) {
    std::string text = trim(call.argument);
    if (text.size() < 7) {
        return replies::syntaxError();
    }
    if (call.session.epsvAll) {
        return afterEpsvAll(call);
    }
    std::vector<std::string> fields = split(text, text[0]);
    if (fields.size() != 5 || !fields[0].empty() || !fields[4].empty()) {
        return replies::syntaxError();
    }
    if (fields[1] != "1" && fields[1] != "2") {
        return {522, "Network protocol not supported, use (1,2)"};
    }
    std::optional<Address> address = Address::parse(fields[2]);
    int port = numberIn(fields[3], 65535);
    if (!address || port <= 0 || (fields[2].find(':') != std::string::npos) != (fields[1] == "2")) {
        return replies::syntaxError();
    }
    return setTarget(call, *address, uint16_t(port));
}

// ---- passive mode ----

std::string epsvText(const std::string &middle, int port) {
    return "Entering Extended Passive Mode (|" + middle + "|" + std::to_string(port) + "|)";
}

/** Listens for the connection of a listing. */
uint16_t listenHere(Call &call, const std::optional<Address> &bind) {
    auto permissions = call.master.permissions();
    uint16_t port = 0;
    call.session.plan.listener = listenInRange(permissions->minPort, permissions->maxPort, 0, bind, port);
    call.session.plan.mode = TransferPlan::Passive;
    return port;
}

/** Lets a slave listen for the file of PRET. A reply when none can. */
std::optional<Reply> listenOnSlave(Call &call, const std::function<std::optional<Address>(const Slave &)> &addressOf,
                                   Address &address) {
    Session &session = call.session;
    TransferPlan &plan = session.plan;
    if (plan.transfer) {
        plan.transfer->abort("reset");
        plan.transfer = nullptr;
    }
    bool isUpload = plan.pretCommand == "STOR";
    std::vector<SlavePtr> slaves;
    if (isUpload) {
        slaves = call.master.slaves.available();
    } else if (std::optional<Entry> file = call.master.vfs.find(plan.path)) {
        slaves = call.master.slaves.available(file->slaves);
    }
    auto selection = call.master.selection(isUpload ? "up" : "down");
    while (SlavePtr slave = selection->choose(slaves, {isUpload ? Direction::Upload : Direction::Download, plan.path},
                                              call.master.vfs)) {
        std::erase(slaves, slave);
        std::optional<Address> found = addressOf(*slave);
        if (!found) {
            continue;
        }
        try {
            plan.transfer = slave->listen(session.encryptData, session.tlsClient || call.name == "CPSV",
                                          found->family());
            plan.slave = slave;
            plan.mode = TransferPlan::Passive;
            address = *found;
            return std::nullopt;
        } catch (const std::exception &e) {
            logWarn("Slave " + slave->name() + " could not listen for a connection, trying another slave: " + e.what());
        }
    }
    return call.name == "EPSV" ? Reply(425, "Can't open data connection: no slave is available for this transfer")
                               : replies::noSlave();
}

Reply pasv(Call &call) {
    Session &session = call.session;
    TransferPlan &plan = session.plan;
    if (session.epsvAll) {
        return afterEpsvAll(call);
    }
    if (plan.pretCommand.empty()) {
        session.resetPlan();
        return {500, "You need to use a client supporting PRET (PRE Transfer) to use PASV"};
    }
    if (call.name == "CPSV" && !session.encryptData) {
        return {500, "CPSV only works for encrypted transfers"};
    }
    Address address = session.localAddress();
    uint16_t port = 0;
    std::string from = "master";
    if (plan.isForListing()) {
        const BindAddresses &own = call.master.dataAddresses();
        std::string configured = call.master.permissions()->pasvAddress;
        try {
            std::optional<Address> announced =
                    configured.empty() ? std::nullopt : std::optional(Address::resolve(configured));
            bool knows = announced && std::any_of(own.addresses().begin(), own.addresses().end(), [&](const Address &a) {
                return a.family() == announced->family();
            });
            std::optional<Address> bind = own.forFamily(knows ? announced->family() : address.family());
            if (std::find(own.addresses().begin(), own.addresses().end(), address) != own.addresses().end()) {
                bind = address; // where the client is connected already
            }
            port = listenHere(call, bind);
            address = announced ? *announced : bind ? *bind : address;
        } catch (const NetError &e) {
            session.resetPlan();
            return {500, e.what()};
        }
    } else {
        std::string withV6, v6Address;
        std::optional<Reply> refusal = listenOnSlave(call, [&](const Slave &slave) {
            std::optional<Address> found = slave.passiveAddress(AF_INET);
            std::optional<Address> other = found ? std::nullopt : slave.passiveAddress(AF_INET6);
            if (other) {
                withV6 = slave.name();
                v6Address = other->text();
            }
            return found;
        }, address);
        if (refusal) {
            session.resetPlan();
            return withV6.empty() ? *refusal : Reply(500, "PASV can only report IPv4 addresses, but " + withV6
                    + " is at " + v6Address)
                    .add("Use EPSV instead (for file transfers, if your client supports OPTS EPSV ADDRESS),"
                         " or active mode (EPRT).");
        }
        port = plan.transfer->port();
        from = plan.slave->name();
    }
    if (address.isV6()) {
        session.resetPlan();
        return Reply(500, "PASV can only report IPv4 addresses, but the master is at " + address.text())
                .add("Use EPSV instead (for file transfers, if your client supports OPTS EPSV ADDRESS),"
                     " or active mode (EPRT).");
    }
    std::string numbers = address.text();
    std::replace(numbers.begin(), numbers.end(), '.', ',');
    return Reply(227, "Entering Passive Mode (" + numbers + "," + std::to_string(port >> 8) + ","
            + std::to_string(port & 0xFF) + ").").add("Using " + from + " for upcoming transfer");
}

Reply epsv(Call &call) {
    Session &session = call.session;
    TransferPlan &plan = session.plan;
    Address local = session.localAddress();
    std::string own = local.isV6() ? "2" : "1", argument = trim(call.argument);
    if (equalsIgnoreCase(argument, "ALL")) {
        session.epsvAll = true;
        return {200, "EPSV ALL command successful"};
    }
    if (!argument.empty()) {
        if (numberIn(argument, 99999) < 0) {
            return replies::syntaxError();
        }
        if ((argument != "1" && argument != "2") || (!session.epsvAddress && argument != own)) {
            return {522, "Network protocol not supported, use (" + (session.epsvAddress ? "1,2" : own) + ")"};
        }
    }
    if (plan.pretCommand.empty()) {
        return {503, "You need to use a client supporting PRET (PRE Transfer) to use EPSV"};
    }
    if (plan.isForListing()) {
        if (!argument.empty() && argument != own) {
            return {522, "Network protocol not supported, use (" + own + ")"};
        }
        const BindAddresses &addresses = call.master.dataAddresses();
        bool here = addresses.isAllInterfaces() || std::find(addresses.addresses().begin(), addresses.addresses().end(),
                                                             local) != addresses.addresses().end();
        bool isBehindNat = !call.master.permissions()->pasvAddress.empty();
        if (!here && !isBehindNat) {
            return Reply(500, "EPSV can't be used for listings on this address")
                    .add("Use active mode (EPRT or PORT), or PASV over IPv4.");
        }
        try {
            std::optional<Address> bind = addresses.isAllInterfaces() ? std::nullopt : here ? std::optional(local)
                    : addresses.forFamily(local.family());
            return {229, epsvText("|", listenHere(call, bind))};
        } catch (const NetError &e) {
            session.resetPlan();
            return {500, e.what()};
        }
    }
    if (!session.epsvAddress) {
        return Reply(500, "EPSV can't be used for file transfers on this site, they go directly to a slave")
                .add("Use active mode (EPRT or PORT), or PASV over IPv4.")
                .add("Clients that support it can send OPTS EPSV ADDRESS ON to get the slave's address.");
    }
    std::string preference = trim(call.master.config()->get("epsv_prefer_ipv6", "0"));
    int first = argument == "2" || (argument.empty() && (preference == "1" || equalsIgnoreCase(preference, "true")))
            ? AF_INET6 : argument == "1" ? AF_INET : local.family();
    Address address = local;
    bool otherFamily = false;
    std::optional<Reply> refusal = listenOnSlave(call, [&](const Slave &slave) {
        std::optional<Address> found = slave.passiveAddress(first);
        std::optional<Address> other = found ? std::nullopt
                                             : slave.passiveAddress(first == AF_INET ? AF_INET6 : AF_INET);
        otherFamily = otherFamily || other;
        return argument.empty() && !found ? other : found;
    }, address);
    if (refusal) {
        return !argument.empty() && otherFamily ? Reply(522, std::string("Network protocol not supported for this "
                "transfer, use (") + (first == AF_INET ? "2" : "1") + ")") : *refusal;
    }
    return {229, epsvText(std::string(address.isV6() ? "2" : "1") + "|" + address.text(), plan.transfer->port())};
}

/** What the client will do next, so that PASV can name the right slave. */
Reply pret(Call &call) {
    Session &session = call.session;
    session.resetPlan();
    size_t space = call.argument.find(' ');
    TransferPlan plan;
    plan.pretCommand = call.argument.substr(0, space);
    std::transform(plan.pretCommand.begin(), plan.pretCommand.end(), plan.pretCommand.begin(), toupper);
    plan.pretArgument = space == std::string::npos ? "" : trim(call.argument.substr(space));
    if (plan.isForListing()) {
        session.plan = std::move(plan);
        return {200, "OK, planning to use master for upcoming LIST transfer"};
    }
    bool isUpload = plan.pretCommand == "STOR";
    if (!isUpload && plan.pretCommand != "RETR") {
        return replies::badParameter();
    }
    if (plan.pretArgument.empty()) {
        return {550, "Unable to get PretRequest Argument"};
    }
    User user = call.account();
    std::string path = resolvePath(session.directory(), plan.pretArgument);
    if (isUpload) {
        if (call.master.vfs.find(path)) {
            return replies::exists();
        }
        if (!isLegalName(nameOf(path))) {
            return replies::badName();
        }
        plan.path = call.master.files.place(session.directory(), plan.pretArgument);
        session.plan = std::move(plan);
        return {200, "OK, planning for upcoming upload"};
    }
    try {
        Entry file = call.master.files.follow(user, path);
        if (!file.isFile()) {
            return {550, "Requested target is not a file"};
        }
        plan.path = file.path;
    } catch (const VfsError &) {
        return replies::unavailable();
    }
    session.plan = std::move(plan);
    return {200, "OK, planning for upcoming download"};
}

// ---- transfers ----

/** The checks of a transfer before a slave is involved; sets the path in the plan. */
std::optional<Reply> prepare(Call &call, const User &user, bool isUpload) {
    Session &session = call.session;
    TransferPlan &plan = session.plan;
    Master &master = call.master;
    auto permissions = master.permissions();
    std::string directory = session.directory();
    if (!session.encryptData && permissions->checkUser("denydatauncrypted", &user, master.accounts)) {
        return Reply(530, "USE SECURE DATA CONNECTION");
    }
    if (plan.mode == TransferPlan::None || (plan.mode == TransferPlan::Passive && plan.pretCommand != call.name)) {
        return replies::badSequence();
    }
    if (call.argument.empty()) {
        return replies::syntaxError();
    }
    if (!plan.pretCommand.empty() && plan.pretCommand != call.name) {
        return Reply(503, call.name + " does not match the PRET command (" + plan.pretCommand + ")");
    }
    if (!plan.pretCommand.empty()
            && resolvePath(directory, plan.pretArgument) != resolvePath(directory, call.argument)) {
        return Reply(503, call.name + " argument does not match PRET");
    }

    std::string path = resolvePath(directory, call.argument);
    if (isUpload) {
        if (master.vfs.find(path)) {
            return replies::exists();
        }
        if (!isLegalName(nameOf(path))) {
            return replies::badName();
        }
        path = master.files.place(directory, call.argument);
        master.files.checkUpload(user, path);
    } else {
        Entry file = master.files.follow(user, path);
        if (!file.isFile()) {
            return Reply(550, "Argument is not a file");
        }
        if (file.uploading && permissions->checkPath("denydownload", &user, master.accounts, directory)) {
            return Reply(400, "No Permission To Download A File Currently Being Uploaded.");
        }
        path = file.path;
        Decision decision = permissions->check("download", user, master.accounts, path, false);
        if (!decision) {
            return replies::denied(decision.reason);
        }
        int64_t cost = int64_t(permissions->creditLoss(user, master.accounts, parentOf(path)) * double(file.size));
        if (cost > 0 && user.credits < cost) {
            return Reply(550, "Not enough credits");
        }
    }
    if (std::optional<std::string> limit = permissions->usedUpLimit(user, master.accounts, parentOf(path), isUpload)) {
        return Reply(550, "Credit limit for period exceeded [" + *limit + "]");
    }
    int64_t running = 0, most = user.number(isUpload ? "maxsimup" : "maxsimdn");
    for (const auto &other : master.sessions()) {
        Session::Info info = other->info();
        running += info.user == user.name
                && info.direction == (isUpload ? Direction::Upload : Direction::Download);
    }
    if (most > 0 && running >= most) {
        return Reply(550, session.text("transfer.err.maxsim", {{"maxsim", std::to_string(running)},
                                                               {"direction", isUpload ? "upload" : "download"}}));
    }
    if (!plan.path.empty() && plan.mode == TransferPlan::Passive && plan.path != path) {
        return replies::badSequence(); // renamed since PASV
    }
    plan.path = path;
    return std::nullopt;
}

/** For active mode: the slave that connects to the client. */
std::optional<Reply> connectSlave(Call &call, bool isUpload) {
    TransferPlan &plan = call.session.plan;
    std::vector<SlavePtr> slaves = isUpload ? call.master.slaves.available()
                                            : call.master.slaves.available(call.master.vfs.get(plan.path).slaves);
    plan.slave = call.master.selection(isUpload ? "up" : "down")->choose(
            slaves, {isUpload ? Direction::Upload : Direction::Download, plan.path}, call.master.vfs);
    if (!plan.slave) {
        return replies::noSlave();
    }
    return std::nullopt;
}

/** From which address the data connection of the client may come. */
std::string allowedPeer(Call &call, const User &user, bool isUpload) {
    bool deniesOthers = call.master.permissions()->checkPath(isUpload ? "deny_upfxp" : "deny_dnfxp", &user,
                                                             call.master.accounts, call.session.directory());
    const Session &session = call.session;
    return deniesOthers ? "*@" + (session.clientAddress ? *session.clientAddress : session.address).longText() : "*@*";
}

Reply replyOf(Call &call, const SlaveTransfer::Status &status, bool isUpload, bool isDeleted) {
    if (!status.failed) {
        return {226, call.session.text("transfer.complete", {{"bytes", formatBytes(status.transferred)},
                {"speed", formatBytes(status.speed()) + "/s"}, {"seconds", formatFloat(float(status.elapsed) / 1000)},
                {"checksum", formatChecksum(status.checksum)}})};
    }
    std::string text = "Transfer failed";
    if (status.isSlow) {
        text = "You are transferring too slow";
    } else if (status.isDenied) {
        text = "You are not allowed to FXP from here.";
    } else if (!call.session.plan.slave->isOnline()) {
        text = "Slave went offline during transfer";
    }
    return Reply(426, text + (isUpload && isDeleted ? ", deleting file" : "")).add(status.error);
}

void announceUpload(Call &call) {
    std::optional<Entry> file = call.master.vfs.find(call.transfer->path);
    std::optional<User> user = call.master.accounts.user(call.user);
    if (!file || !user) {
        return;
    }
    size_t dot = file->name.rfind('.');
    std::string extension = dot == std::string::npos || dot == 0 ? "" : file->name.substr(dot + 1), upper = extension;
    std::transform(upper.begin(), upper.end(), upper.begin(), [](unsigned char c) { return char(toupper(c)); });
    int64_t speed = file->transferTime > 0 ? file->size / file->transferTime * 1000 : 0;
    Values values{{"user", user->name}, {"group", user->group}, {"file", file->name}, {"ext", extension},
            {"extLowerCase", lowerCase(extension)}, {"extUpperCase", upper}, {"size", formatBytes(file->size)},
            {"speed", formatBytes(speed) + "/s"}};
    call.master.announce("store", file->path, [values](Announcer &to) {
        Values all = values;
        all["path"] = to.path.substr(0, to.path.rfind('/')); // of the directory
        to.say("store", all);
    });
}

/** After the plugins: what they delete does not count, and nobody hears of it. */
void countTransfer(Call &call, const Reply &reply, bool isUpload) {
    if (!call.transfer || (isUpload && !call.master.vfs.find(call.transfer->file))) {
        return;
    }
    const FinishedTransfer &transfer = *call.transfer;
    if (reply.code == 226) {
        plugin::Event event{isUpload ? plugin::Event::Uploaded : plugin::Event::Downloaded};
        event.user = call.user;
        event.path = transfer.path;
        event.slave = transfer.slave;
        event.bytes = transfer.bytes;
        event.millis = transfer.millis;
        call.master.publish(event);
        if (isUpload) {
            announceUpload(call);
        }
    }
    if (transfer.bytes <= 0) {
        return;
    }
    std::string directory = parentOf(transfer.path);
    Master &master = call.master;
    User user = call.account();
    auto permissions = master.permissions();
    double factor = isUpload ? permissions->creditGain(user, master.accounts, directory)
                             : -permissions->creditLoss(user, master.accounts, directory);
    bool counts = !permissions->checkPath(isUpload ? "nostatsup" : "nostatsdn", &user, master.accounts, directory);
    master.accounts.update(user.name, [&](User &u) {
        u.credits += int64_t(factor * double(transfer.bytes));
        if (counts) {
            (isUpload ? u.uploaded : u.downloaded).add(transfer.bytes, 1, transfer.millis);
        }
    });
}

Reply runTransfer(Call &call, const User &user, bool isUpload) {
    Session &session = call.session;
    TransferPlan &plan = session.plan;
    Master &master = call.master;
    if (std::optional<Reply> refusal = prepare(call, user, isUpload)) {
        return *refusal;
    }
    if (plan.mode == TransferPlan::Active) {
        if (std::optional<Reply> refusal = connectSlave(call, isUpload)) {
            return *refusal;
        }
    }
    bool started = false;
    Vfs::Ref file;
    if (isUpload) {
        file = master.vfs.createUpload(plan.path, user.name, user.group, plan.slave->name());
    }
    if (plan.mode == TransferPlan::Active) {
        try {
            plan.transfer = plan.slave->connect(plan.target->first, plan.target->second, session.encryptData,
                                                session.tlsClient);
        } catch (const std::exception &e) {
            if (master.vfs.find(file)) {
                master.vfs.remove(plan.path);
            }
            return replies::noSlave().add(e.what());
        }
    }
    std::shared_ptr<SlaveTransfer> transfer = plan.transfer;
    SlaveTransfer::Status status;
    try {
        file = file ? file : master.vfs.fileAt(plan.path);
        master.vfs.transferStarted(file, transfer);
        session.print({150, "File status okay; about to open data connection " + std::string(isUpload ? "to " : "from ")
                + plan.slave->name() + "."});
        transfer->start(isUpload ? Direction::Upload : Direction::Download, plan.path, session.type, plan.position,
                        allowedPeer(call, user, isUpload), call.minSpeed, call.maxSpeed);
        started = true;
        session.waitFor(transfer, plan.path, [&] {
            std::string path = isUpload ? master.vfs.pathOf(file) : "";
            if (!path.empty()) {
                master.vfs.setSize(path, transfer->status().transferred);
            }
        });
        status = transfer->status();
    } catch (const std::exception &e) { // the slave or the client is gone
        transfer->abort("The transfer did not start");
        status = transfer->status();
        status.failed = true;
        status.error = e.what();
    }

    std::string path = file ? master.vfs.pathOf(file) : "";
    if (isUpload && !path.empty()) {
        try {
            bool deletes = status.transferred == 0
                    || ((session.isAborted() || status.failed) && master.config()->isTrue("delete.upload.on.abort", false));
            if (deletes) {
                master.vfs.transferEnded(file, transfer);
                std::optional<Entry> entry = master.vfs.find(file);
                if (entry && status.transferred == 0 && !started) {
                    master.vfs.remove(path);
                } else if (entry) {
                    master.files.remove(*entry);
                }
                path.clear();
            } else if (status.failed) {
                master.vfs.setSize(path, status.transferred);
                master.vfs.setLastModified(path, nowMillis());
                master.vfs.transferEnded(file, transfer);
            } else {
                master.vfs.uploadCompleted(file, status.transferred, plan.position == 0 ? status.checksum : 0,
                                           status.elapsed);
                master.vfs.transferEnded(file, transfer);
            }
        } catch (const VfsError &e) {
            logDebug(plan.path + " was deleted during the upload: " + e.what());
            path.clear();
        }
    } else if (file) {
        master.vfs.transferEnded(file, transfer);
        if (!isUpload && !status.failed && !path.empty()) {
            master.vfs.countDownload(path, status.elapsed);
        }
    }

    if (isUpload && path.empty() && started && !master.vfs.find(plan.path)) {
        // Deleted meanwhile, maybe before the slave made the file
        master.slaves.deleteFile(plan.path, {plan.slave->name()});
    }

    if (started) {
        call.transfer = {path.empty() ? plan.path : path, plan.slave->name(), status.transferred, status.elapsed,
                status.checksum, plan.position > 0, status.isSlow, file};
    }
    return replyOf(call, status, isUpload, path.empty());
}

Reply transfer(Call &call, bool isUpload) {
    struct Reset { // whatever happens, the next transfer starts with a new plan
        Session &session;
        ~Reset() { session.resetPlan(); }
    } reset{call.session};
    try {
        return runTransfer(call, call.account(), isUpload);
    } catch (const AccessDenied &e) {
        return replies::denied(e.reason);
    } catch (const VfsError &e) {
        return e.kind == VfsError::Exists ? replies::exists() : replies::unavailable();
    }
}

// ---- SITE XDUPE: which files are there already, when one of them is sent ----

Reply siteXdupe(Call &call) {
    int &mode = call.session.dupeMode;
    if (call.argument.empty()) {
        return {200, mode == 0 ? "Extended dupe mode is disabled."
                : "Extended dupe mode " + std::to_string(mode) + " is enabled."};
    }
    int64_t wanted;
    try {
        wanted = parseLong(call.argument);
    } catch (const std::invalid_argument &) {
        return replies::syntaxError();
    }
    if (wanted < 0 || wanted > 4) {
        return replies::badParameter();
    }
    mode = int(wanted);
    return {200, "Activated extended dupe mode " + std::to_string(mode) + "."};
}

/** The names as the mode wants them: on lines of at most 66 characters (1, 2) or 1010 (4), or as they are (3). */
std::vector<std::string> dupeLines(int mode, const std::vector<Entry> &files) {
    constexpr size_t SHORT = 66, LONG = 1010;
    std::vector<std::string> lines;
    std::string line; // of more than one name
    for (const Entry &file : files) {
        if (!file.isFile()) {
            continue;
        }
        const std::string &name = file.name;
        if (mode == 3 || (mode == 2 && name.size() <= SHORT)) {
            lines.push_back(name);
        } else if ((mode == 1 || mode == 2) && name.size() > SHORT) {
            lines.push_back(name.substr(0, SHORT - 1));
        } else if (mode == 1 && name.size() + line.size() > SHORT) {
            lines.push_back(line);
            line = name;
        } else if (mode == 1 || (mode == 4 && line.size() + name.size() <= LONG)) {
            line += (line.empty() ? "" : " ") + name;
        }
    }
    if (!line.empty()) {
        lines.push_back(line);
    }
    return lines;
}

std::optional<Reply> refuseDupe(Call &call) {
    std::string name = call.argument;
    if (call.name == "PRET") {
        if (!equalsIgnoreCase(name.substr(0, 5), "STOR ")) {
            return std::nullopt;
        }
        name = trim(name.substr(5));
    }
    const std::string directory = call.session.directory();
    if (name.empty() || !call.master.vfs.find(resolvePath(directory, name))) {
        return std::nullopt;
    }
    Reply reply = replies::exists();
    try {
        for (const std::string &line : dupeLines(call.session.dupeMode, call.master.files.list(call.account(), directory))) {
            reply.add("X-DUPE: " + line);
        }
    } catch (const VfsError &) { // the directory is gone
        return std::nullopt;
    }
    return reply;
}

} // namespace

void addTransferCommands(Commands &commands) {
    commands.add("XDupe.doSITE_XDUPE", siteXdupe);
    commands.before("STOR", 10, refuseDupe);
    commands.before("PRET", 10, refuseDupe);
    const std::pair<const char *, Reply (*)(Call &)> all[] = {{"PBSZ", pbsz}, {"PROT", prot}, {"SSCN", sscn},
            {"TYPE", type}, {"REST", rest}, {"SYST", syst}, {"PORT", port}, {"EPRT", eprt}, {"PASVandCPSV", pasv},
            {"EPSV", epsv}, {"PRET", pret}, {"STRU", [](Call &call) { return only(call, "F"); }},
            {"MODE", [](Call &call) { return only(call, "S"); }},
            {"RETR", [](Call &call) { return transfer(call, false); }},
            {"STOR", [](Call &call) { return transfer(call, true); }}};
    for (const auto &[name, command] : all) {
        commands.add(std::string("DataConnectionHandler.do") + name, command);
    }
    constexpr int AFTER_PLUGINS = 1000000;
    commands.after("RETR", AFTER_PLUGINS, [](Call &call, Reply &reply) { countTransfer(call, reply, false); });
    commands.after("STOR", AFTER_PLUGINS, [](Call &call, Reply &reply) { countTransfer(call, reply, true); });
}

} // namespace drftpd
