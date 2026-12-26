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
#include "accounts.h"

#include "text.h"

#include <algorithm>
#include <charconv>
#include <filesystem>
#include <set>
#include <unistd.h>

namespace drftpd {

// ---- host masks ----

HostMask HostMask::parse(const std::string &text) {
    size_t at = text.find('@');
    HostMask mask{at == std::string::npos ? "*" : text.substr(0, at),
            at == std::string::npos ? text : text.substr(at + 1)};
    mask.ident = mask.ident.empty() ? "*" : mask.ident;
    mask.host = mask.host.empty() ? "*" : mask.host;
    return mask;
}

bool HostMask::matchesHost(const Address &address, std::optional<std::string> &hostName) const {
    if (host.find('/') != std::string::npos) {
        return address.inNetwork(host);
    }
    if (globMatches(host, address.text(), false) || globMatches(host, address.longText(), false)) {
        return true;
    }
    if (host.find_first_not_of("0123456789.*?") == std::string::npos) {
        return false; // a mask of digits is not one of a host name
    }
    if (!hostName) {
        hostName = address.hostName();
    }
    return !hostName->empty() && globMatches(host, *hostName, false);
}

bool HostMask::matchesIdent(const std::string &given) const {
    return !needsIdent() || globMatches(ident, given, false);
}

static const char MASK_CLASS[] = "org.drftpd.common.util.HostMask";

std::vector<HostMask> HostMask::listFromJson(const Json &json) {
    std::vector<HostMask> masks;
    for (const Json &item : json.items()) {
        masks.push_back({item.string("_identMask"), item.string("_hostMask")});
    }
    return masks;
}

Json HostMask::listToJson(const std::vector<HostMask> &masks) {
    std::vector<Json> items;
    for (const HostMask &mask : masks) {
        Json item = Json::object(MASK_CLASS);
        item.set("_hostMask", mask.host);
        item.set("_identMask", mask.ident);
        items.push_back(std::move(item));
    }
    return Json::collection(std::string(MASK_CLASS) + "Collection", std::move(items));
}

// ---- statistics ----

void TransferCounts::add(int64_t moreBytes, int64_t moreFiles, int64_t moreMillis) {
    for (size_t i = 0; i < 4; i++) {
        bytes[i] += moreBytes;
        files[i] += moreFiles;
        millis[i] += moreMillis;
    }
}

void TransferCounts::remove(Period period, int64_t lessBytes, int64_t lessMillis) {
    bytes[period] = std::max<int64_t>(0, bytes[period] - lessBytes);
    files[period] = std::max<int64_t>(0, files[period] - 1);
    millis[period] = std::max<int64_t>(0, millis[period] - lessMillis);
}

void TransferCounts::reset(Period period) {
    bytes[period] = files[period] = millis[period] = 0;
}

void TransferCounts::read(const Json &json, const std::string &direction) {
    auto readArray = [&](const char *name, std::array<int64_t, 4> &values) {
        const std::vector<Json> &items = json.at(direction + name).items();
        for (size_t i = 0; i < 4 && i < items.size(); i++) {
            values[i] = items[i].number();
        }
    };
    readArray("Bytes", bytes);
    readArray("Files", files);
    readArray("MilliSeconds", millis);
}

void writeCounts(Json &json, const TransferCounts &up, const TransferCounts &down) {
    auto write = [&](const char *name, const char *type, const std::array<int64_t, 4> &values) {
        json.set(name, Json::collection(type, std::vector<Json>(values.begin(), values.end())));
    };
    write("_uploadedBytes", "[J", up.bytes);
    write("_downloadedBytes", "[J", down.bytes);
    write("_downloadedFiles", "[I", down.files);
    write("_downloadedMilliSeconds", "[J", down.millis);
    write("_uploadedFiles", "[I", up.files);
    write("_uploadedMilliSeconds", "[J", up.millis);
}

// ---- User ----

static bool contains(const std::vector<std::string> &list, const std::string &text) {
    return std::find(list.begin(), list.end(), text) != list.end();
}

static std::vector<std::string> readStrings(const Json &json) {
    std::vector<std::string> list;
    for (const Json &item : json.items()) {
        list.push_back(item.text());
    }
    return list;
}

static Json writeStrings(const std::vector<std::string> &list) {
    return Json::collection("java.util.ArrayList", std::vector<Json>(list.begin(), list.end()));
}

static std::vector<Json::Member> unknownMembers(const Json &json, const std::set<std::string> &known) {
    std::vector<Json::Member> unknown;
    for (const auto &member : json.members()) {
        if (!known.count(member.first)) {
            unknown.push_back(member);
        }
    }
    return unknown;
}

bool User::isMemberOf(const std::string &groupName) const {
    return group == groupName || contains(groups, groupName);
}

bool User::allows(const std::string &ident, const Address &address) const {
    std::optional<std::string> hostName;
    return std::any_of(masks.begin(), masks.end(), [&](const HostMask &mask) {
        return mask.matchesHost(address, hostName) && mask.matchesIdent(ident);
    });
}

int64_t User::number(const std::string &key) const {
    const Json *value = data.find(KEYS, key);
    return value ? value->number() : 0;
}

std::string User::text(const std::string &key) const {
    const Json *value = data.find(KEYS, key);
    return value ? value->text() : "";
}

double User::ratio() const {
    const Json *value = data.find(KEYS, "ratio");
    return value ? value->real() : 0;
}

void User::setRatio(double ratio) {
    char text[64];
    std::string number(text, std::to_chars(text, text + sizeof text, float(ratio), std::chars_format::fixed).ptr);
    data.set(KEYS, "ratio", Json::boxed("float", number.find('.') == std::string::npos ? number + ".0" : number));
}

std::vector<User::Certificate> User::certificates() const {
    std::vector<Certificate> all;
    for (const std::string &entry : split(text("cert_fingerprints"), ' ')) { // "SHA256:<fingerprint>|<date>"
        size_t bar = entry.find('|');
        std::string fingerprint = canonicalFingerprint(entry.substr(0, bar));
        if (!fingerprint.empty()) {
            all.emplace_back(fingerprint, bar == std::string::npos ? "" : entry.substr(bar + 1));
        }
    }
    return all;
}

bool User::hasCertificate(const std::string &fingerprint) const {
    std::vector<Certificate> all = certificates();
    return std::any_of(all.begin(), all.end(), [&](const Certificate &c) { return c.first == fingerprint; });
}

void User::addCertificate(const std::string &fingerprint) {
    std::vector<Certificate> all = certificates();
    all.emplace_back(fingerprint, formatTime(nowMillis(), "%Y-%m-%d"));
    setCertificates(all);
}

void User::removeCertificate(const std::string &fingerprint) {
    std::vector<Certificate> all = certificates();
    std::erase_if(all, [&](const Certificate &c) { return c.first == fingerprint; });
    setCertificates(all);
}

void User::setCertificates(const std::vector<Certificate> &all) {
    std::string text;
    for (const auto &[fingerprint, date] : all) {
        text += (text.empty() ? "SHA256:" : " SHA256:") + fingerprint + "|" + date;
    }
    if (all.empty()) {
        data.remove(KEYS, "cert_fingerprints");
    } else {
        setText("cert_fingerprints", text);
    }
}

User User::fromJson(const Json &json) {
    User user;
    user.name = json.string("_username");
    user.group = json.string("_group");
    user.groups = readStrings(json.at("_groups"));
    user.masks = HostMask::listFromJson(json.at("_hostMasks"));
    int64_t format = json.at("_encryption").number();
    if (format < 0 || format > int64_t(PasswordFormat::Argon2)) {
        throw std::runtime_error("unknown password format " + std::to_string(format));
    }
    user.format = PasswordFormat(format);
    user.password = json.string("_password");
    user.data = Metadata::fromJson(json.at("_data"));
    user.credits = json.at("_credits").number();
    user.idleTime = json.at("_idleTime").number();
    user.lastReset = json.at("_lastReset").number();
    user.uploaded.read(json, "_uploaded");
    user.downloaded.read(json, "_downloaded");
    user.unknown = unknownMembers(json, {"@type", "_encryption", "_password", "_data", "_lastReset", "_credits",
            "_group", "_groups", "_hostMasks", "_idleTime", "_username", "_uploadedBytes", "_downloadedBytes",
            "_downloadedFiles", "_downloadedMilliSeconds", "_uploadedFiles", "_uploadedMilliSeconds"});
    return user;
}

Json User::toJson() const {
    Json json = Json::object("org.drftpd.master.usermanager.encryptedjavabeans.EncryptedBeanUser");
    json.set("_encryption", int64_t(format));
    json.set("_password", password);
    json.set("_data", data.toJson());
    json.set("_lastReset", lastReset);
    json.set("_credits", credits);
    json.set("_group", group);
    json.set("_groups", writeStrings(groups));
    json.set("_hostMasks", HostMask::listToJson(masks));
    json.set("_idleTime", idleTime);
    json.set("_username", name);
    writeCounts(json, uploaded, downloaded);
    for (const auto &member : unknown) {
        json.set(member.first, member.second);
    }
    return json;
}

// ---- Group ----

bool Group::isAdmin(const std::string &user) const {
    return contains(admins, user);
}

int64_t Group::number(const std::string &key) const {
    const Json *value = data.find(KEYS, key);
    return value ? value->number() : 0;
}

double Group::real(const std::string &key) const {
    const Json *value = data.find(KEYS, key);
    return value ? value->real() : 3; // the ratios that a group may use
}

Group Group::fromJson(const Json &json) {
    Group group;
    group.name = json.string("_groupname");
    group.admins = readStrings(json.at("_admins"));
    group.data = Metadata::fromJson(json.at("_data"));
    group.unknown = unknownMembers(json, {"@type", "_data", "_admins", "_groupname"});
    return group;
}

Json Group::toJson() const {
    Json json = Json::object("org.drftpd.master.usermanager.javabeans.BeanGroup");
    json.set("_data", data.toJson());
    json.set("_admins", writeStrings(admins));
    json.set("_groupname", name);
    for (const auto &member : unknown) {
        json.set(member.first, member.second);
    }
    return json;
}

// ---- Accounts ----

Accounts::Accounts(const std::string &userdata, PasswordFormat format, int64_t commitDelayMillis)
    : _users(userdata + "/users/javabeans/"), _groups(userdata + "/groups/javabeans/"), _delay(commitDelayMillis),
      _format(format) {
    auto load = [](const std::string &directory, auto &map, auto fromJson) {
        std::filesystem::create_directories(directory);
        for (const auto &file : std::filesystem::directory_iterator(directory)) {
            std::string path = file.path().string();
            if (file.path().extension() != ".json") {
                continue;
            }
            try {
                auto value = fromJson(Json::parse(readFile(path)));
                if (value.name != file.path().stem().string()) {
                    throw std::runtime_error("it is for " + value.name);
                }
                map[value.name] = {value, false};
            } catch (const std::runtime_error &e) {
                logError("Error loading " + path + ": " + e.what());
            }
        }
        return !std::filesystem::is_empty(directory);
    };
    bool any = load(_users, _userMap, User::fromJson);
    load(_groups, _groupMap, Group::fromJson);
    if (!any) {
        addGroup("drftpd");
        addGroup("siteop");
        createUser("drftpd", "drftpd", "drftpd");
        update("drftpd", [](User &user) {
            user.groups = {"siteop"};
            user.masks = {{"*", "127.0.0.1"}, {"*", "0:0:0:0:0:0:0:1"}};
            user.setText("comment", "Auto-Generated");
            user.setText("tagline", "drftpd");
        });
        logInfo("No users found, created user drftpd with password drftpd for connections from this machine");
    }
    _saver = std::thread([this] {
        std::unique_lock lock(_mutex);
        while (!_stopping) {
            _wake.wait(lock, [this] { return _dirty || _stopping; });
            _wake.wait_for(lock, std::chrono::milliseconds(_delay), [this] { return _stopping; });
            lock.unlock();
            flush();
            lock.lock();
        }
    });
}

Accounts::~Accounts() {
    {
        std::lock_guard lock(_mutex);
        _stopping = true;
        _wake.notify_all();
    }
    _saver.join();
    flush();
}

void Accounts::flush() {
    std::lock_guard saving(_saveMutex);
    std::vector<std::pair<std::string, std::string>> files;
    {
        std::lock_guard lock(_mutex);
        _dirty = false;
        for (auto &[name, user] : _userMap) {
            if (std::exchange(user.dirty, false)) {
                files.emplace_back(_users + name + ".json", user.value.toJson().print());
            }
        }
        for (auto &[name, group] : _groupMap) {
            if (std::exchange(group.dirty, false)) {
                files.emplace_back(_groups + name + ".json", group.value.toJson().print());
            }
        }
    }
    for (const auto &[path, content] : files) {
        try {
            replaceFile(path, content);
        } catch (const std::runtime_error &e) {
            logError(e.what());
        }
    }
}

std::optional<User> Accounts::user(const std::string &name) const {
    std::lock_guard lock(_mutex);
    auto it = _userMap.find(name);
    return it == _userMap.end() ? std::nullopt : std::optional(it->second.value);
}

std::vector<User> Accounts::users() const {
    std::lock_guard lock(_mutex);
    std::vector<User> users;
    for (const auto &[name, user] : _userMap) {
        users.push_back(user.value);
    }
    return users;
}

std::optional<User> Accounts::find(const std::function<bool(const User &)> &isIt) const {
    std::lock_guard lock(_mutex);
    for (const auto &[name, user] : _userMap) {
        if (isIt(user.value)) {
            return user.value;
        }
    }
    return std::nullopt;
}

std::optional<Group> Accounts::group(const std::string &name) const {
    std::lock_guard lock(_mutex);
    auto it = _groupMap.find(name);
    return it == _groupMap.end() ? std::nullopt : std::optional(it->second.value);
}

std::vector<Group> Accounts::groups() const {
    std::lock_guard lock(_mutex);
    std::vector<Group> groups;
    for (const auto &[name, group] : _groupMap) {
        groups.push_back(group.value);
    }
    return groups;
}

void Accounts::checkNewName(const std::string &kind, const std::string &name) {
    static const std::string letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_";
    static const std::set<std::string, IgnoreCaseLess> devices = {"con", "prn", "aux", "nul"};
    std::string stem = name.substr(0, name.find('.'));
    bool device = devices.count(stem) || (stem.size() == 4 && isdigit(static_cast<unsigned char>(stem[3]))
            && (equalsIgnoreCase(stem.substr(0, 3), "com") || equalsIgnoreCase(stem.substr(0, 3), "lpt")));
    if (name.empty() || name.size() > 32 || name.find_first_not_of(letters + ".-") != std::string::npos
            || name[0] == '.' || name[0] == '-' || name.back() == '.' || device) {
        throw InvalidName("Invalid " + kind + " name: use 1-32 characters among A-Z a-z 0-9 . _ - starting with a "
                "letter, a digit or _ (no trailing dot, no reserved device name like con or nul)");
    }
}

void Accounts::checkUserName(const std::string &name, const std::string &except) const {
    checkNewName("user", name);
    for (const auto &[existing, user] : _userMap) {
        if (existing == name || (equalsIgnoreCase(existing, name) && existing != except)) {
            throw AccountError(existing == name ? user.value.isDeleted()
                    ? "User " + name + " is deleted but not purged, purge it first"
                    : "User " + name + " already exists" : "User " + name + " already exists as " + existing);
        }
    }
}

void Accounts::createUser(const std::string &name, const std::string &group, const std::string &password) {
    User user;
    user.name = name;
    user.group = group;
    user.format = _format;
    user.password = encodePassword(user.format, password);
    for (const char *key : {"maxlogins", "maxloginsip", "maxsimup", "maxsimdn"}) {
        user.setInt(key, 0);
    }
    for (const char *key : {"created", "lastseen", "ban_time"}) {
        user.setDate(key, nowMillis());
    }
    user.setLong("wkly_allotment", 0);
    user.setLong("monthly_allotment", 0);
    user.setRatio(0);
    user.setText("comment", "");
    user.setText("ircident", "");
    user.setText("tagline", "no tagline");
    {
        std::lock_guard lock(_mutex);
        checkUserName(name, "");
        _userMap[name] = {user, true};
    }
    flush();
}

void Accounts::addGroup(const std::string &name) {
    std::lock_guard lock(_mutex);
    if (!_groupMap.count(name)) {
        Group group;
        group.name = name;
        group.setInt("groupslots", 0);
        group.setInt("leechslots", 0);
        group.data.set(Group::KEYS, "created", Json::boxed("date", std::to_string(nowMillis())));
        _groupMap[name] = {group, true};
    }
}

void Accounts::createGroup(const std::string &name) {
    {
        std::lock_guard lock(_mutex);
        checkGroupName(name, "");
    }
    addGroup(name);
    flush();
}

void Accounts::checkGroupName(const std::string &name, const std::string &except) const {
    checkNewName("group", name);
    for (const auto &[existing, group] : _groupMap) {
        if (existing == name || (equalsIgnoreCase(existing, name) && existing != except)) {
            throw AccountError("Group " + name + " already exists" + (existing == name ? "" : " as " + existing));
        }
    }
}

std::vector<std::string> Accounts::renameGroup(const std::string &from, const std::string &to) {
    std::vector<std::string> changed;
    {
        std::lock_guard lock(_mutex);
        auto it = _groupMap.find(from);
        if (it == _groupMap.end()) {
            throw AccountError("Group " + from + " does not exist");
        }
        checkGroupName(to, from);
        Group group = it->second.value;
        group.name = to;
        _groupMap.erase(it);
        _groupMap[to] = {group, true};
        for (auto &[name, user] : _userMap) {
            if (user.value.isMemberOf(from)) {
                user.value.group = user.value.group == from ? to : user.value.group;
                std::replace(user.value.groups.begin(), user.value.groups.end(), from, to);
                user.dirty = true;
                changed.push_back(name);
            }
        }
    }
    flush(); // the new file first
    std::lock_guard saving(_saveMutex);
    unlink((_groups + from + ".json").c_str());
    return changed;
}

void Accounts::removeUser(const std::string &name) {
    std::lock_guard saving(_saveMutex);
    std::lock_guard lock(_mutex);
    if (!_userMap.erase(name)) {
        throw AccountError("User " + name + " does not exist");
    }
    unlink((_users + name + ".json").c_str());
}

void Accounts::removeGroup(const std::string &name) {
    std::lock_guard saving(_saveMutex);
    std::lock_guard lock(_mutex);
    for (const auto &[userName, user] : _userMap) {
        if (user.value.isMemberOf(name)) {
            throw AccountError("Group " + name + " still has members, " + userName + " is one");
        }
    }
    if (!_groupMap.erase(name)) {
        throw AccountError("Group " + name + " does not exist");
    }
    unlink((_groups + name + ".json").c_str());
}

void Accounts::renameUser(const std::string &from, const std::string &to) {
    {
        std::lock_guard lock(_mutex);
        auto it = _userMap.find(from);
        if (it == _userMap.end()) {
            throw AccountError("User " + from + " does not exist");
        }
        checkUserName(to, from);
        User user = it->second.value;
        user.name = to;
        _userMap.erase(it);
        _userMap[to] = {user, true};
        for (auto &[name, group] : _groupMap) {
            for (std::string &admin : group.value.admins) {
                if (admin == from) {
                    admin = to;
                    group.dirty = true;
                }
            }
        }
    }
    flush(); // the new file first
    std::lock_guard saving(_saveMutex);
    unlink((_users + from + ".json").c_str());
}

bool Accounts::update(const std::string &name, const std::function<void(User &)> &change) {
    std::lock_guard lock(_mutex);
    auto it = _userMap.find(name);
    if (it == _userMap.end()) {
        return false;
    }
    change(it->second.value);
    it->second.dirty = _dirty = true;
    _wake.notify_all();
    return true;
}

bool Accounts::updateGroup(const std::string &name, const std::function<void(Group &)> &change) {
    std::lock_guard lock(_mutex);
    auto it = _groupMap.find(name);
    if (it == _groupMap.end()) {
        return false;
    }
    change(it->second.value);
    it->second.dirty = _dirty = true;
    _wake.notify_all();
    return true;
}

void Accounts::setDeleted(const std::string &name, bool deleted) {
    addGroup("deleted");
    update(name, [&](User &user) {
        std::erase(user.groups, "deleted");
        if (deleted) {
            user.groups.push_back("deleted");
        }
    });
    if (deleted) {
        for (const Group &group : groups()) {
            if (group.isAdmin(name)) {
                updateGroup(group.name, [&](Group &g) { std::erase(g.admins, name); });
            }
        }
    }
    flush();
}

void Accounts::setPassword(const std::string &name, const std::string &password) {
    PasswordFormat format = _format;
    std::string encoded = encodePassword(format, password); // takes long on purpose, so not with the lock
    update(name, [&](User &user) {
        user.format = format;
        user.password = encoded;
    });
    flush();
}

bool Accounts::checkPassword(const std::string &name, const std::string &password) {
    std::optional<User> user = this->user(name);
    if (!user || !drftpd::checkPassword(user->format, user->password, password)) {
        return false;
    }
    if (user->format != _format) {
        try {
            setPassword(name, trim(password));
        } catch (const std::invalid_argument &e) {
            logWarn("The password of " + name + " keeps its old format: " + e.what());
        }
    }
    return true;
}

bool Accounts::isGroupAdmin(const User &user) const {
    for (const Group &group : groups()) {
        if (group.isAdmin(user.name) && user.isMemberOf(group.name)) {
            return true;
        }
    }
    return false;
}

bool Accounts::isGroupAdminOf(const User &admin, const User &other) const {
    if (other.isAdmin() || (other.name != admin.name && isGroupAdmin(other))) {
        return false;
    }
    for (const Group &group : groups()) {
        if (group.isAdmin(admin.name) && admin.isMemberOf(group.name) && other.isMemberOf(group.name)) {
            return true;
        }
    }
    return false;
}

std::vector<HostMask> Accounts::allMasks() const {
    std::lock_guard lock(_mutex);
    std::vector<HostMask> masks;
    for (const auto &[name, user] : _userMap) {
        if (!user.value.isDeleted()) {
            masks.insert(masks.end(), user.value.masks.begin(), user.value.masks.end());
        }
    }
    return masks;
}

bool Accounts::knowsAddress(const Address &address, bool &needsIdent) const {
    std::optional<std::string> hostName;
    bool known = false;
    needsIdent = false;
    for (const HostMask &mask : allMasks()) {
        if (mask.matchesHost(address, hostName)) {
            known = true;
            needsIdent = needsIdent || mask.needsIdent();
        }
    }
    return known;
}

bool Accounts::knowsAddress(const Address &address, const std::string &ident) const {
    std::optional<std::string> hostName;
    std::vector<HostMask> masks = allMasks();
    return std::any_of(masks.begin(), masks.end(), [&](const HostMask &mask) {
        return mask.matchesIdent(ident) && mask.matchesHost(address, hostName);
    });
}

std::vector<TransferCounts::Period> Accounts::endedPeriods(const tm &local, bool weekStartsOnMonday) {
    std::vector<TransferCounts::Period> ended;
    if (local.tm_hour != 0) {
        return ended;
    }
    if (local.tm_mday == 1) {
        ended.push_back(TransferCounts::Month);
    }
    if (local.tm_wday == (weekStartsOnMonday ? 1 : 0)) {
        ended.push_back(TransferCounts::Week);
    }
    ended.push_back(TransferCounts::Day);
    return ended;
}

void Accounts::newHour(const tm &local, bool weekStartsOnMonday) {
    std::vector<TransferCounts::Period> ended = endedPeriods(local, weekStartsOnMonday);
    if (ended.empty()) {
        return;
    }
    std::lock_guard lock(_mutex);
    for (auto &[name, stored] : _userMap) {
        User &user = stored.value;
        auto allot = [&](const char *key) {
            int64_t credits = user.number(key);
            user.credits = credits > 0 ? credits : user.credits;
        };
        for (auto period = ended.rbegin(); period != ended.rend(); ++period) {
            user.uploaded.reset(*period);
            user.downloaded.reset(*period);
            if (*period == TransferCounts::Week) {
                allot("wkly_allotment");
            } else if (*period == TransferCounts::Month) {
                allot("monthly_allotment");
            }
        }
        stored.dirty = true;
    }
    _dirty = true;
    _wake.notify_all();
}

} // namespace drftpd
