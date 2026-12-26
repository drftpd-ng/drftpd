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

#include <cstdlib>
#include <ctime>
#include <set>

/** LIST, MLSD, MLST and STAT. */
namespace drftpd {

namespace {

enum class Style { List, Machine };

struct Listing {
    Call &call;
    User user;
    bool showSlaves, fullDate = false;
    std::set<std::string> online = {}; // the slaves that are available

    bool isAvailable(const Entry &file) const {
        for (const std::string &slave : file.slaves) {
            if (online.count(slave)) {
                return true;
            }
        }
        return false;
    }
};

std::string join(const std::vector<std::string> &items) {
    std::string all;
    for (const std::string &item : items) {
        all += (all.empty() ? "" : ",") + item;
    }
    return all;
}

/** Aligned to the right, counted in characters. */
std::string pad(const std::string &text, size_t width) {
    size_t length = 0;
    for (size_t at = 0; at < text.size(); length++) {
        nextCodePoint(text, at);
    }
    return length < width ? std::string(width - length, ' ') + text : text;
}

std::string listDate(int64_t millis, bool full) {
    constexpr int64_t HALF_A_YEAR = 183LL * 24 * 60 * 60 * 1000;
    if (millis < 0) {
        return "------------";
    }
    static const char *const MONTHS[] = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov",
            "Dec"};
    time_t seconds = millis / 1000;
    tm t{};
    localtime_r(&seconds, &t);
    char day[8];
    snprintf(day, sizeof day, " %2d ", t.tm_mday % 100);
    const char *rest = full ? "%H:%M:%S %Y" : std::llabs(nowMillis() - millis) > HALF_A_YEAR ? " %Y" : "%H:%M";
    return MONTHS[t.tm_mon] + std::string(day) + formatTime(millis, rest);
}

/** As ls -l prints it. */
std::string listLine(const Listing &listing, const Entry &e) {
    const char *mode = e.isLink() ? "lrw-rw-rw-" : e.isDirectory() ? "drwxrwxrwx"
            : !e.slaves.empty() && !listing.isAvailable(e) ? "----------" : "-rw-rw-rw-";
    return std::string(mode) + (e.isDirectory() ? " 3 " : " 1 ") + pad(e.user, 8) + " "
            + pad(e.isFile() && listing.showSlaves && !e.slaves.empty() ? join(e.slaves) : e.group, 8) + " "
            + std::to_string(e.size) + " " + listDate(e.lastModified, listing.fullDate) + " " + e.name
            + (e.isLink() ? " -> " + e.target : "") + "\r\n";
}

/** The facts of RFC 3659, and the name. */
std::string factLine(const Entry &e, const std::string &name) {
    std::string line = e.isLink() ? "type=OS.unix=slink:" + e.target + ";" : e.isFile() ? "type=file;" : "type=dir;";
    bool isStored = e.isFile() && !e.slaves.empty();
    if (isStored && e.checksum != 0) {
        line += "x.crc32=" + formatChecksum(e.checksum) + ";";
    }
    char fraction[8];
    snprintf(fraction, sizeof fraction, ".%03d", int(e.lastModified % 1000));
    line += "size=" + std::to_string(e.size) + ";modify=" + formatTime(e.lastModified, "%Y%m%d%H%M%S", true) + fraction
            + ";unix.owner=" + e.user + ";unix.group=" + e.group + ";";
    if (isStored) {
        line += "x.slaves=" + join(e.slaves) + ";";
        if (e.transferTime != 0) {
            line += "x.xfertime=" + std::to_string(e.transferTime) + ";";
        }
    }
    return line + " " + name + "\r\n";
}

std::string listDirectory(const Listing &listing, const std::string &path, Style style) {
    Master &master = listing.call.master;
    std::vector<Entry> content = master.files.list(listing.user, path);
    std::vector<Entry> added = master.plugins.listingEntries(path, content);
    if (std::optional<Entry> reason = master.nukes.reasonEntry(path)) {
        added.push_back(*reason);
    }
    bool marksOffline = master.config()->isTrue("files.offline.enabled", true);
    std::string text = style == Style::List ? "total 0\r\n" : "";
    auto print = [&](const Entry &e) {
        text += style == Style::List ? listLine(listing, e) : factLine(e, e.name);
    };
    for (const Entry &e : content) {
        if (marksOffline && e.isFile() && !listing.isAvailable(e)) {
            Entry mark = e;
            mark.name = listing.call.session.text("files.offline.filename", {{"ofilename", e.name}});
            mark.group = listing.showSlaves ? join(e.slaves) : e.group;
            mark.slaves.clear();
            print(mark);
        }
        print(e);
    }
    for (const Entry &e : added) {
        print(e);
    }
    return text;
}

Listing newListing(Call &call) {
    Listing listing{call, call.account(), equalsIgnoreCase(call.setting("slavenames", "false"), "true")};
    for (const SlavePtr &slave : call.master.slaves.available()) {
        listing.online.insert(slave->name());
    }
    return listing;
}

/** Takes the options from the argument, and gives the name of the directory. */
std::string readOptions(const std::string &argument, std::string &options) {
    std::string rest = trim(argument);
    while (!rest.empty() && rest[0] == '-') {
        size_t end = std::min(rest.find(' '), rest.size());
        options += rest.substr(1, end - 1);
        rest = trim(rest.substr(end));
    }
    return rest;
}

/** Sends the text over the data connection that was agreed. */
void sendData(Session &session, const std::string &bytes) {
    constexpr int CONNECT_TIMEOUT = 30000, WRITE_TIMEOUT = 60000;
    TransferPlan &plan = session.plan;
    Fd fd;
    if (plan.mode == TransferPlan::Passive) {
        fd = acceptOne(plan.listener.get(), CONNECT_TIMEOUT, session.stopFlag());
    } else {
        const auto &[address, port] = *plan.target;
        fd = connectTo(address, port, session.master.dataAddresses().forFamily(address.family()), 0, CONNECT_TIMEOUT,
                       session.stopFlag());
    }
    DataStream stream(std::move(fd), session.encryptData ? session.master.dataTls : nullptr, session.tlsClient,
                      session.stopFlag());
    if (session.encryptData) {
        stream.handshake(CONNECT_TIMEOUT);
    }
    auto lastProgress = Clock::now();
    for (size_t sent = 0; sent < bytes.size();) {
        size_t count = stream.write(bytes.data() + sent, bytes.size() - sent, 1000);
        sent += count;
        if (count > 0) {
            lastProgress = Clock::now();
        } else if (Clock::now() - lastProgress > std::chrono::milliseconds(WRITE_TIMEOUT)) {
            throw NetError("The client does not read the listing");
        }
    }
    stream.finish();
}

/** LIST and MLSD */
Reply list(Call &call, Style style) {
    Session &session = call.session;
    struct Reset {
        Session &session;
        ~Reset() { session.resetPlan(); }
    } reset{session};
    if (session.plan.mode == TransferPlan::None || (session.plan.mode == TransferPlan::Passive
            && !session.plan.listener)) {
        return replies::badSequence();
    }
    std::string options, name = style == Style::List ? readOptions(call.argument, options) : trim(call.argument);
    if (style == Style::Machine && !name.empty() && name[0] == '-') {
        throw ImproperUsage();
    }
    Listing listing = newListing(call);
    listing.fullDate = options.find('T') != std::string::npos;
    if (!session.encryptData
            && call.master.permissions()->checkUser("denydiruncrypted", &listing.user, call.master.accounts)) {
        return {550, "Secure Listing Required"};
    }
    std::string text;
    try {
        Entry directory = call.master.files.follow(listing.user, resolvePath(session.directory(), name));
        if (!directory.isDirectory()) {
            return replies::badParameter();
        }
        text = toLatin1(listDirectory(listing, directory.path, style)); // as the names are on the control connection
    } catch (const VfsError &) {
        return replies::unavailable();
    }
    session.print({150, "File status okay; about to open data connection."});
    try {
        sendData(session, text);
    } catch (const NetError &e) {
        return {425, e.what()};
    }
    return Reply(226, "Closing data connection").add(session.text("statusline"));
}

/** One entry, over the control connection. */
std::optional<Reply> mlst(Call &call) {
    call.required();
    try {
        Entry entry = call.master.files.get(call.account(), resolvePath(call.session.directory(), call.argument));
        call.session.printText("250- Listing " + call.argument + "\r\n" + factLine(entry, call.argument));
    } catch (const VfsError &) {
        return replies::unavailable();
    }
    return Reply(250, "End");
}

std::optional<Reply> stat(Call &call) {
    Session &session = call.session;
    if (call.argument.empty()) {
        User user = call.account();
        return Reply(211, "End of status").add(session.text("daemon.stat", {
                {"ssl.enabled", session.isEncrypted() ? "Yes" : "No"}, {"user", user.name},
                {"user.ip", (session.clientAddress ? *session.clientAddress : session.address).longText()},
                {"user.timeout", std::to_string(user.idleTime)},
                {"conns", std::to_string(call.master.sessions().size())}, {"version", displayVersion()}}));
    }
    std::string options, name = readOptions(call.argument, options);
    Listing listing = newListing(call);
    listing.fullDate = options.find('T') != std::string::npos;
    try {
        Entry directory = call.master.files.follow(listing.user, resolvePath(session.directory(), name));
        if (!directory.isDirectory()) {
            return replies::badParameter();
        }
        session.printText("213-STAT\r\n" + listDirectory(listing, directory.path, Style::List));
    } catch (const VfsError &) {
        return replies::unavailable();
    }
    return Reply(213, "End of STAT");
}

} // namespace

void addListCommands(Commands &commands) {
    commands.add("ListHandler.doLIST", [](Call &call) { return list(call, Style::List); });
    commands.add("ListHandler.doMLSD", [](Call &call) { return list(call, Style::Machine); });
    commands.add("ListHandler.doMLST", mlst);
    commands.add("ListHandler.doSTAT", stat);
}

} // namespace drftpd
