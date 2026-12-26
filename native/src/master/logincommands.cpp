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

/** USER, PASS and the rest of the login. */
namespace drftpd {

namespace {

bool hasShownCertificateOf(const Session &session, const User &user) {
    return !session.certificate.empty() && user.hasCertificate(session.certificate);
}

std::optional<Reply> checkCertificate(Call &call, const User &user) {
    if (hasShownCertificateOf(call.session, user)
            || !call.master.permissions()->checkUser("usercertrequired", &user, call.master.accounts)) {
        return std::nullopt;
    }
    if (!call.master.asksForCertificates) {
        logWarn("'" + user.name + "' matches usercertrequired in perms.conf but clients are not asked for a "
                "certificate: set ssl.client_auth=want in master.conf and restart");
    }
    return Reply(530, "Client certificate required");
}

/** Whether the site has room for one more connection of the user. */
std::optional<Reply> checkLimits(Call &call, const User &user) {
    auto permissions = call.master.permissions();
    std::vector<std::shared_ptr<Session>> sessions = call.master.sessions();
    bool isExempt = permissions->exempt && permissions->exempt->allows(&user, call.master.accounts);
    if (int64_t(sessions.size()) > int64_t(permissions->maxUsers) + (isExempt ? permissions->maxExempt : 0)) {
        return Reply(550, "The site is full, try again later.");
    }
    int64_t ofUser = 0, fromAddress = 0;
    for (const auto &session : sessions) {
        if (session->user() == user.name) {
            ofUser++;
            fromAddress += session->address == call.session.address;
        }
    }
    int64_t most = user.number("maxlogins"), mostFromAddress = user.number("maxloginsip");
    if (most > 0 && most <= ofUser) {
        return Reply(530, "Sorry, your account is restricted to " + std::to_string(most) + " simultaneous logins.");
    }
    if (mostFromAddress > 0 && mostFromAddress <= fromAddress) {
        return Reply(530, "Sorry, your maximum number of connections from this IP (" + std::to_string(mostFromAddress)
                + ") has been reached.");
    }
    if (user.number("ban_time") > nowMillis()) {
        return Reply(530, "Sorry you are banned until " + formatDate(user.number("ban_time")) + "! ("
                + user.text("banreason") + ")");
    }
    if (permissions->checkUser(call.session.isEncrypted() ? "userrejectsecure" : "userrejectinsecure", &user,
                               call.master.accounts)) {
        return Reply(530, call.session.isEncrypted() ? "USE INSECURE CONNECTION" : "USE SECURE CONNECTION");
    }
    return std::nullopt;
}

/** The path from "/home/${user}", or empty when that gives no good one. */
std::string homePath(std::string text, const User &user) {
    text = trim(text);
    for (const auto &[placeholder, value] : {std::pair<std::string, std::string>{"${user}", user.name},
                                             {"${group}", user.group}}) {
        for (size_t at; (at = text.find(placeholder)) != std::string::npos;) {
            if (!isLegalName(value) || value.find("${") != std::string::npos) {
                return "";
            }
            text.replace(at, placeholder.size(), value);
        }
    }
    while (text.size() > 1 && text.back() == '/') {
        text.pop_back();
    }
    return text.find("${") == std::string::npos && text.find('\\') == std::string::npos && !text.empty()
            && resolvePath("/", text) == text ? text : "";
}

std::string homeDirectory(Master &master, const User &user) {
    std::string setting = user.text("homedir");
    std::string path = homePath(trim(setting).empty() ? master.config()->get("homedir", "") : setting, user);
    if (path.empty()) {
        return "/";
    }
    auto visible = [&]() -> std::string {
        try {
            Entry entry = master.files.follow(user, path);
            return entry.isDirectory() ? entry.path : "";
        } catch (const VfsError &) {
            return "";
        }
    };
    std::string found = visible();
    if (found.empty() && master.config()->isTrue("homedir.create", false) && !master.vfs.find(path)) {
        try {
            master.files.follow(user, parentOf(path));
            master.files.makeDirectory(user, path);
        } catch (const VfsError &e) {
            logDebug("No home directory for " + user.name + ": " + e.what());
        } catch (const AccessDenied &e) {
            logInfo("No home directory for " + user.name + ": " + e.what());
        }
        found = visible();
    }
    return found.empty() ? "/" : found;
}

Reply login(Call &call, const User &user, int code) {
    Session &session = call.session;
    session.loggedIn(user.name, homeDirectory(call.master, user));
    call.user = user.name;
    session.loginFailed = false;
    call.master.accounts.update(user.name, [](User &u) {
        const char *owner = "org.drftpd.statistics.master.metadata.StatsUserData";
        const Json *logins = u.data.find(owner, "logins");
        u.data.set(owner, "logins", Json::boxed("int", std::to_string(logins ? logins->number() + 1 : 1)));
        u.setDate("lastseen", nowMillis());
    });
    logInfo("'" + user.name + "' logged in with a "
            + (hasShownCertificateOf(session, user) ? code == 232 ? "certificate" : "password and a certificate"
                                                    : "password"));
    plugin::Event event{plugin::Event::Login};
    event.user = user.name;
    call.master.publish(event);
    if (session.killGhosts) {
        for (const auto &other : call.master.sessions()) {
            Session::Info info = other->info();
            if (other->id != session.id && info.user == user.name && nowMillis() - info.lastActive > 30000) {
                other->stop("Killed on self request by using '!' prefix");
            }
        }
    }
    Reply reply(code, session.text("pass.success"));
    try {
        std::string welcome = loadText("welcome.txt");
        if (!trim(welcome).empty()) {
            reply.add(welcome);
        }
    } catch (const std::exception &e) {
        logDebug(e.what());
    }
    return reply;
}

std::optional<Reply> user(Call &call) {
    Session &session = call.session;
    session.loginFailed = true;
    session.loggedOut();
    session.claimedUser.clear();
    session.loggedInWithCertificate = false;
    if (!session.clientAddress) {
        session.clientAddress = session.address;
    }
    std::string name = call.argument;
    if (!name.empty() && name[0] == '!') {
        session.killGhosts = true;
        name.erase(0, 1);
    }
    if (name.empty()) {
        return replies::syntaxError();
    }
    std::optional<User> account = call.master.accounts.user(name);
    if (!account) {
        return Reply(530, "No such user found: " + name);
    }
    if (account->isDeleted()) {
        std::string reason = account->text("reason");
        return reason.empty() ? replies::denied() : Reply(530, reason);
    }
    if (AccountRules::isExpired(*account)) {
        return replies::denied();
    }
    auto permissions = call.master.permissions();
    if (permissions->allowConnections && !permissions->allowConnections->allows(&*account, call.master.accounts)) {
        return permissions->denyReason.empty() ? replies::denied() : Reply(530, permissions->denyReason);
    }
    if (!account->allows(session.ident, *session.clientAddress)) {
        return replies::denied();
    }
    if (std::optional<Reply> refusal = checkLimits(call, *account)) {
        return refusal;
    }
    if (std::optional<Reply> refusal = checkCertificate(call, *account)) {
        return refusal;
    }
    if (hasShownCertificateOf(session, *account)
            && permissions->checkUser("usercertlogin", &*account, call.master.accounts)) {
        session.loggedInWithCertificate = true;
        return login(call, *account, 232);
    }
    session.loginFailed = false;
    session.claimedUser = account->name;
    return Reply(331, call.master.theme()->format("user.success", Session::values(account)));
}

std::optional<Reply> pass(Call &call) {
    Session &session = call.session;
    if (!call.user.empty()) {
        return session.loggedInWithCertificate ? Reply(230, session.text("pass.success")) : replies::badSequence();
    }
    session.loginFailed = true;
    std::optional<User> account = session.claimedUser.empty() ? std::nullopt
                                                              : call.master.accounts.user(session.claimedUser);
    if (!account || account->isDeleted()) {
        return replies::badSequence();
    }
    if (std::optional<Reply> refusal = checkCertificate(call, *account)) {
        return refusal;
    }
    if (!call.master.accounts.checkPassword(account->name, call.argument)) {
        logInfo("Wrong password for '" + account->name + "'");
        return Reply(530, call.master.theme()->format("pass.fail", {{"user", account->name}}));
    }
    // Others may have logged in since USER
    if (std::optional<Reply> refusal = checkLimits(call, *account)) {
        return refusal;
    }
    return login(call, *account, 230);
}

/** From a bouncer: ident@address:host name */
std::optional<Reply> idnt(Call &call) {
    Session &session = call.session;
    session.loginFailed = true;
    if (session.clientAddress) {
        return Reply(530, "Multiple IDNT commands");
    }
    if (!session.isBouncer) {
        return replies::denied();
    }
    size_t at = call.argument.find('@'), colon = call.argument.rfind(':');
    if (at == std::string::npos || colon == std::string::npos || colon < at) {
        return replies::syntaxError();
    }
    // the host name has no colon, but an IPv6 address has some
    std::optional<Address> address = Address::parse(call.argument.substr(at + 1, colon - at - 1));
    if (!address) {
        return Reply(501, "IDNT FAILED: " + call.argument.substr(at + 1, colon - at - 1) + " is not an IP address");
    }
    session.clientAddress = address;
    session.ident = call.argument.substr(0, at);
    session.loginFailed = false;
    return std::nullopt;
}

std::optional<Reply> quit(Call &call) {
    call.session.stop("");
    return Reply(221, call.session.text("quit.success"));
}

std::optional<Reply> auth(Call &call) {
    if (!call.master.controlTls) {
        return Reply(400, "SSL not configured");
    }
    if (call.session.isEncrypted()) {
        return replies::badSequence();
    }
    if (!equalsIgnoreCase(call.argument, "TLS") && !equalsIgnoreCase(call.argument, "SSL")
            && !equalsIgnoreCase(call.argument, "TLS-C") && !equalsIgnoreCase(call.argument, "TLS-P")) {
        return replies::badParameter();
    }
    try {
        call.session.startTls({234, "AUTH " + call.argument + " successful"});
    } catch (const NetError &e) {
        logDebug(std::string("AUTH: ") + e.what());
        call.session.stop(e.what());
    }
    return std::nullopt;
}

// ---- SITE CERT: the certificates of the own account ----

std::string shownFingerprint(const std::string &fingerprint) {
    return "SHA256:" + fingerprint;
}

Reply addCertificate(Call &call, const User &user) {
    const std::string &fingerprint = call.session.certificate;
    if (!Permission(call.setting("selfadd", "=siteop")).allows(&user, call.master.accounts)) {
        return replies::denied();
    }
    if (fingerprint.empty()) {
        return {550, "No client certificate on this connection"};
    }
    if (call.session.isBouncer) { // it can be the certificate of the bouncer, the same for all its users
        return {550, "Not possible through a bouncer, ask a siteop to add your certificate"};
    }
    Reply reply(200, "Certificate added to your account");
    call.master.accounts.update(user.name, [&](User &u) {
        if (u.hasCertificate(fingerprint)) {
            reply = Reply(200, "This certificate is already on your account");
        } else if (u.certificates().size() >= User::MAX_CERTIFICATES) {
            reply = Reply(550, "An account can hold at most " + std::to_string(User::MAX_CERTIFICATES) + " certificates");
        } else {
            u.addCertificate(fingerprint);
            reply.add(shownFingerprint(fingerprint));
        }
    });
    return reply;
}

Reply removeCertificate(Call &call, const User &user, const std::string &text) {
    std::string fingerprint = canonicalFingerprint(text);
    if (fingerprint.empty()) {
        return {501, "Not a SHA-256 fingerprint (64 hex digits)"};
    }
    Reply reply(550, "This certificate is not on your account");
    call.master.accounts.update(user.name, [&](User &u) {
        if (u.hasCertificate(fingerprint)) {
            u.removeCertificate(fingerprint);
            reply = Reply(200, "Certificate removed from your account");
        }
    });
    return reply;
}

Reply listCertificates(Call &call, User user, const std::string &name) {
    if (!name.empty() && name != user.name) {
        if (!user.isAdmin()) {
            return replies::denied();
        }
        std::optional<User> other = call.master.accounts.user(name);
        if (!other) {
            return {550, "User " + name + " not found"};
        }
        user = *other;
    }
    std::vector<User::Certificate> all = user.certificates();
    Reply reply(200, std::to_string(all.size()) + " certificate(s) on the account of " + user.name);
    for (const auto &[fingerprint, date] : all) {
        reply.add(shownFingerprint(fingerprint) + (date.empty() ? "" : " added " + date));
    }
    return reply;
}

/** [add | del <fingerprint> | list [<user>]] */
Reply siteCert(Call &call) {
    User user = call.account();
    std::string argument = trim(call.argument);
    size_t space = argument.find(' ');
    std::string action = lowerCase(argument.substr(0, space));
    std::string rest = space == std::string::npos ? "" : trim(argument.substr(space));
    if (action.empty()) {
        if (call.session.certificate.empty()) {
            return {200, "No client certificate on this connection"};
        }
        return Reply(200, hasShownCertificateOf(call.session, user) ? "This certificate is on your account"
                : "This certificate is not on your account").add(shownFingerprint(call.session.certificate));
    }
    if (action == "add" && rest.empty()) {
        return addCertificate(call, user);
    }
    if (action == "del" && !rest.empty()) {
        return removeCertificate(call, user, rest);
    }
    if (action == "list") {
        return listCertificates(call, user, rest);
    }
    throw ImproperUsage();
}

} // namespace

void addLoginCommands(Commands &commands) {
    commands.add("CertificateHandler.doSITE_CERT", siteCert);
    commands.add("LoginHandler.doUSER", user);
    commands.add("LoginHandler.doPASS", pass);
    commands.add("LoginHandler.doIDNT", idnt);
    commands.add("LoginHandler.doQUIT", quit);
    commands.add("DataConnectionHandler.doAUTH", auth);
}

} // namespace drftpd
