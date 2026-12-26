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

#include "requests.h"

#include "session.h"
#include "text.h"

#include <algorithm>

namespace drftpd {

namespace {

const std::string DATA_CLASS = "org.drftpd.request.master.metadata.RequestData";
const std::string ITEM_CLASS = "org.drftpd.request.master.metadata.RequestEntry";
const std::string USER_CLASS = "org.drftpd.request.master.metadata.RequestUserData";
constexpr int64_t DEFAULT_MINIMUM = 1 << 20, MOST = int64_t(1) << 40;

Reply internalError() {
    return {500, "Internal Server error occurred, stopping execution"};
}

std::string oneWord(const Call &call) {
    std::vector<std::string> words = call.words();
    if (words.size() != 1) {
        throw ImproperUsage();
    }
    return words[0];
}

bool hasData(const Entry &file) {
    return file.isFile() && !file.uploading && file.size > 0;
}

bool mayBeUser(const std::string &name) { // files that the master found on a slave belong to "drftpd"
    return !name.empty() && name != "drftpd";
}

int64_t numberOf(const User &user, const char *key) {
    const Json *value = user.data.find(USER_CLASS, key);
    return value ? value->number() : 0;
}

} // namespace

// ---- the configuration ----

void Requests::load(Host &) {
    reload();
    auto addCommand = [&](const char *name, Reply (Requests::*command)(Call &)) {
        _master.commands.add(std::string("Request.doSITE_") + name, [this, command](Call &call) -> Reply {
            std::lock_guard lock(_changing);
            try {
                return (this->*command)(call);
            } catch (const VfsError &e) {
                logWarn(call.name + ": " + e.what());
                return internalError();
            }
        });
    };
    addCommand("REQUEST", &Requests::add);
    addCommand("REQUESTS", &Requests::list);
    addCommand("REQFILLED", &Requests::fill);
    addCommand("REQDELETE", &Requests::remove);
    addCommand("FIXREQUESTS", &Requests::repair);
    auto afterwards = [&](const char *command, const std::function<void(const std::vector<std::string> &)> &change) {
        _master.commands.after(command, 100, [this, change](Call &call, Reply &reply) {
            if (reply.code != 200) {
                return;
            }
            std::lock_guard lock(_changing);
            try {
                change(call.words());
            } catch (const VfsError &e) {
                logWarn("The requests stay as they are after " + call.name + ": " + e.what());
            }
        });
    };
    afterwards("SITE RENUSER", [this](const auto &words) { userRenamed(words.at(0), words.at(1)); });
    afterwards("SITE DELUSER", [this](const auto &words) { userDeleted(words.at(0)); });
    _master.whenPeriodEnds([this](TransferCounts::Period period) {
        for (const User &user : period == TransferCounts::Week ? _master.accounts.users() : std::vector<User>()) {
            if (numberOf(user, "weekReqs") != 0) {
                count(user.name, "weekReqs", 0);
            }
        }
    });
    if (Properties::loadConfig("plugins/request.conf").isTrue("request.createpath", false)) {
        _master.vfs.createDirectories(settings()->directory);
    }
}

void Requests::reload() {
    Properties config = Properties::loadConfig("plugins/request.conf");
    const std::string defaultDate = "yyyy-MM-dd @ HH:mm";
    DatePattern date(defaultDate, true);
    try {
        date = DatePattern(config.get("request.dateformat", defaultDate), true);
    } catch (const std::runtime_error &e) {
        logError(std::string("request.conf: ") + e.what());
    }
    std::vector<Pattern> denied;
    for (int i = 1; const std::string *regex = config.find("request.deny." + std::to_string(i)); i++) {
        denied.emplace_back(*regex, true);
    }
    std::string credit = trim(config.get("reqfilled.credit", ""));
    bool isRunner = equalsIgnoreCase(credit, "runner");
    if (!isRunner && !credit.empty() && !equalsIgnoreCase(credit, "uploaders")) {
        logWarn("request.conf: reqfilled.credit must be uploaders or runner, not " + credit + "; using uploaders");
    }
    auto settings = std::make_shared<const Settings>(Settings{
            resolvePath("/", trim(config.get("request.dirpath", "/REQUESTS"))),
            config.get("request.prefix", "REQUEST-by."), config.get("reqfilled.prefix", "FILLED-for."), date,
            int(parseLong(trim(config.get("request.weekmax", "0")))), Permission(config.get("request.weekexempt", "")),
            config.isTrue("request.weekdecrease", false), denied, minimumOf(config), !isRunner});
    std::lock_guard lock(_mutex);
    _settings = settings;
}

int64_t Requests::minimumOf(const Properties &config) {
    const std::string *text = config.find("reqfilled.minsize");
    if (!text) {
        return DEFAULT_MINIMUM;
    }
    static const Pattern format("[0-9]{1,16}([KMGTPE]I?)?B?", true);
    try {
        int64_t minimum = format.matches(trim(*text)) ? parseBytes(trim(*text)) : 0;
        if (minimum >= 1 && minimum <= MOST) {
            return minimum;
        }
    } catch (const std::invalid_argument &) {
    }
    logWarn("request.conf: reqfilled.minsize must be a size such as 500KiB or 1GB, up to 1TiB, not " + *text
            + "; using 1MiB");
    return DEFAULT_MINIMUM;
}

std::shared_ptr<const Requests::Settings> Requests::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

std::string Requests::directoryFor(const Call &call) const {
    return resolvePath("/", call.setting("request.dirpath", settings()->directory));
}

// ---- the requests, which are kept with the directory ----

Requests::Items Requests::items(const std::string &directory) const {
    Items items;
    _master.vfs.get(directory);
    if (std::optional<Json> data = _master.vfs.metadata(directory, DATA_CLASS, "requests")) {
        for (const Json &item : data->at("_requests").items()) {
            items.push_back({item.string("_name"), item.string("_user"), item.string("_prefix"),
                             item.at("_creationTime").number()});
        }
    }
    return items;
}

void Requests::store(const std::string &directory, const Items &items) const {
    std::vector<Json> all;
    for (const Item &item : items) {
        Json json = Json::object(ITEM_CLASS);
        json.set("_user", item.user);
        json.set("_name", item.name);
        json.set("_prefix", item.prefix);
        json.set("_creationTime", item.created);
        all.push_back(json);
    }
    Json data = Json::object(DATA_CLASS);
    data.set("_requests", Json::collection("java.util.ArrayList", all));
    _master.vfs.setMetadata(directory, DATA_CLASS, "requests", data);
}

Requests::Items::iterator Requests::find(Items &items, const std::string &name) {
    return std::find_if(items.begin(), items.end(), [&](const Item &item) { return item.name == name; });
}

/** 0 sets it to 0. */
void Requests::count(const std::string &user, const char *key, int change) {
    _master.accounts.update(user, [&](User &u) {
        int64_t number = change == 0 ? 0 : std::max<int64_t>(0, numberOf(u, key) + change);
        u.data.set(USER_CLASS, key, Json::boxed("int", std::to_string(number)));
    });
}

// ---- the commands ----

void Requests::announce(const char *type, const Call &call, const std::string &directory, const Item &item,
                        const std::string &credited) {
    std::optional<User> issuer = _master.accounts.user(call.user), owner = _master.accounts.user(item.user);
    Values values{{"requestroot", directory}, {"requestname", item.name}, {"issuer", call.user},
            {"issuerGroup", issuer ? issuer->group : ""}, {"owner", item.user},
            {"ownerGroup", owner ? owner->group : ""}, {"credited", credited}};
    _master.announce(type, "", [values, key = std::string(type)](Announcer &to) {
        bool tellsCredits = !values.at("credited").empty() && to.hasText(key + ".uploaders");
        to.say(tellsCredits ? key + ".uploaders" : key, values);
    });
}

Reply Requests::add(Call &call) {
    auto settings = this->settings();
    std::string name = oneWord(call), directory = directoryFor(call);
    User user = call.account();
    if (settings->perWeek != 0 && numberOf(user, "weekReqs") >= settings->perWeek
            && !settings->unlimited.allows(&user, _master.accounts)) {
        return {530, "Access denied - You have reached max(" + std::to_string(settings->perWeek)
                + ") number of requests per week"};
    }
    Items items = this->items(directory);
    if (!isLegalName(name) || std::any_of(settings->denied.begin(), settings->denied.end(),
                                          [&](const Pattern &denied) { return denied.find(name); })) {
        return replies::denied();
    }
    if (find(items, name) != items.end()) {
        return {500, "Request already exists"};
    }
    Item item{name, user.name, settings->prefix, nowMillis() / 1000};
    const Values values{{"user", user.name}, {"request.name", name}, {"request.root", directory}};
    try {
        _master.vfs.createDirectory(joinPath(directory, item.directory()), user.name, user.group);
    } catch (const VfsError &e) {
        return {550, call.session.text(e.kind == VfsError::Exists ? "request.exists" : "request.error", values)};
    }
    items.push_back(item);
    store(directory, items);
    count(user.name, "requests", 1);
    count(user.name, "weekReqs", 1);
    announce("request", call, directory, item);
    return {257, call.session.text("request.success", values)};
}

Reply Requests::list(Call &call) {
    if (!call.argument.empty()) {
        throw ImproperUsage();
    }
    Reply reply = replies::ok();
    Items items = this->items(directoryFor(call));
    reply.add(call.session.text("requests.header"));
    for (size_t i = 0; i < items.size(); i++) {
        time_t created = items[i].created;
        tm local{};
        localtime_r(&created, &local);
        reply.add(call.session.text("requests.list", {{"num", std::to_string(i + 1)}, {"request.name", items[i].name},
                {"request.user", items[i].user}, {"request.date", settings()->date.format(local)}}));
    }
    if (items.empty()) {
        reply.add("Currently no requests");
    }
    return reply.add(call.session.text("requests.footer"));
}

Reply Requests::remove(Call &call) {
    std::string name = oneWord(call), directory = directoryFor(call);
    User user = call.account();
    Items items = this->items(directory);
    auto item = find(items, name);
    const Values values{{"user", user.name}, {"request.name", name}, {"request.root", directory}};
    if (item == items.end()) {
        return {500, call.session.text("reqfilled.notfound", values)};
    }
    if (item->user != user.name
            && !Permission(call.setting("request.deleteOthers", "=siteop")).allows(&user, _master.accounts)) {
        return {550, call.session.text("reqdel.notowner", values)};
    }
    if (std::optional<Entry> entry = _master.vfs.find(joinPath(directory, item->directory()))) {
        if (!entry->isDirectory()) {
            return internalError();
        }
        _master.files.remove(*entry);
    }
    announce("reqdel", call, directory, *item);
    items.erase(item);
    store(directory, items);
    if (settings()->givesBack) {
        count(user.name, "weekReqs", -1);
    }
    return replies::ok().add(call.session.text("reqdel.success", values));
}

Reply Requests::repair(Call &call) {
    if (!call.argument.empty()) {
        throw ImproperUsage();
    }
    std::string directory = directoryFor(call);
    Reply reply = replies::ok();
    Items items = this->items(directory);
    std::set<std::string, IgnoreCaseLess> known;
    int repaired = 0;
    for (auto item = items.begin(); item != items.end();) {
        std::string name = item->directory();
        std::optional<Entry> entry = _master.vfs.find(joinPath(directory, name));
        if (!entry) {
            std::optional<User> user = _master.accounts.user(item->user);
            if (!user) {
                reply.add("Request " + item->name + " created by unknown user " + item->user + ", deleting");
                item = items.erase(item);
                store(directory, items);
                continue;
            }
            reply.add("Found missing directory " + name + ", Creating");
            _master.vfs.createDirectory(joinPath(directory, name), user->name, user->group);
            repaired++;
        } else if (!entry->isDirectory()) {
            return internalError();
        }
        known.insert(name);
        ++item;
    }
    for (const Entry &entry : _master.vfs.list(directory)) {
        if (!entry.isDirectory() || known.count(entry.name)) {
            continue;
        }
        if (entry.size > 0) {
            reply.add("Found unexpected directory " + entry.name + ", which is not empty. Please check manually");
            continue;
        }
        reply.add("Found unexpected directory " + entry.name + ", which is empty. Removing");
        _master.files.remove(entry);
        repaired++;
    }
    return reply.add("We have successfully fixed " + std::to_string(repaired) + " directories");
}

void Requests::userRenamed(const std::string &from, const std::string &to) {
    const std::string directory = settings()->directory;
    Items items = this->items(directory);
    for (Item &item : items) {
        if (!equalsIgnoreCase(item.user, from)) {
            continue;
        }
        std::optional<Entry> entry = _master.vfs.find(joinPath(directory, item.directory()));
        item.user = to;
        std::string path = joinPath(directory, item.directory());
        if (entry && entry->isDirectory() && !_master.vfs.find(path)) {
            _master.files.move(*entry, path);
        }
        store(directory, items);
    }
}

void Requests::userDeleted(const std::string &name) {
    const std::string directory = settings()->directory;
    Items items = this->items(directory);
    for (auto item = items.begin(); item != items.end();) {
        std::optional<Entry> entry = _master.vfs.find(joinPath(directory, item->directory()));
        if (!equalsIgnoreCase(item->user, name) || (entry && !entry->isDirectory())) {
            ++item;
            continue;
        }
        if (entry) {
            _master.files.remove(*entry);
        }
        item = items.erase(item);
        store(directory, items);
    }
}

// ---- SITE REQFILLED ----

Reply Requests::fill(Call &call) {
    auto settings = this->settings();
    std::string name = oneWord(call), directory = directoryFor(call);
    User user = call.account();
    Items items = this->items(directory);
    auto item = find(items, name);
    Values values{{"user", user.name}, {"request.name", name}};
    if (item == items.end()) {
        return {500, call.session.text("reqfilled.notfound", values)};
    }
    values["request.owner"] = item->user;
    values["request.minsize"] = formatBytes(settings->minimum);
    const Entry entry = _master.vfs.get(joinPath(directory, item->directory()));
    const bool isAllowed = Permission(call.setting("request.fill.override", "=siteop")).allows(&user, _master.accounts);
    std::vector<std::string> comments, credited;
    auto refuse = [&](const std::string &reason) {
        Reply reply(550, call.session.text("reqfilled." + reason, values));
        reply.lines = comments;
        return reply;
    };
    Fill fill;
    if (settings->creditsUploaders) {
        fill = check(entry.path);
        for (const auto &[path, why] : fill.ignored) {
            values["request.sfvdir"] = path;
            comments.push_back(call.session.text("reqfilled.sfvignored." + why, values));
        }
    } else {
        _master.files.walk(entry, [&](const Entry &file) { fill.files.push_back(file); });
        std::erase_if(fill.files, [](const Entry &file) { return !hasData(file); });
    }
    if (fill.files.empty()) {
        comments.clear();
        return refuse("empty");
    }
    int64_t total = 0;
    if (settings->creditsUploaders) {
        if (fill.problem && !isAllowed) {
            values["request.sfvdir"] = fill.problem->path;
            values["request.sfvpresent"] = std::to_string(fill.problem->present);
            values["request.sfvtotal"] = std::to_string(fill.problem->total);
            return refuse(fill.problem->problem == Fill::SfvDirectory::Incomplete ? "incomplete"
                    : fill.problem->problem == Fill::SfvDirectory::Pending ? "sfvpending" : "sfverror");
        }
        credited = uploaders(fill, settings->minimum, total);
        if (total < settings->minimum) {
            return refuse("toosmall");
        }
        if (credited.empty() && !isAllowed) {
            return refuse("nouploader");
        }
    } else {
        bool isUploader = false;
        for (const Entry &file : fill.files) {
            isUploader |= file.user == user.name;
            total += isAllowed || file.user == user.name ? file.size : 0;
        }
        if (!isUploader && !isAllowed) {
            return refuse("notuploader");
        }
        if (total < settings->minimum) {
            return refuse("toosmall");
        }
        credited = {user.name};
    }
    try {
        _master.files.moveOrMerge(entry, joinPath(directory, settings->filledPrefix + item->user + "-" + item->name));
    } catch (const VfsError &e) {
        return {500, call.session.text(e.kind == VfsError::Exists ? "reqfilled.exists" : "reqfilled.error", values)};
    }
    const Item filled = *item;
    items.erase(item);
    store(directory, items);
    std::string names;
    for (const std::string &uploader : credited) {
        count(uploader, "requestsFilled", 1);
        names += (names.empty() ? "" : ", ") + uploader;
    }
    announce("reqfilled", call, directory, filled,
             !settings->creditsUploaders ? "" : names.empty() ? "nobody" : names);
    values["request.credited"] = names;
    Reply reply(200, call.session.text("reqfilled.success", values));
    if (settings->creditsUploaders) {
        reply.lines = comments;
        reply.add(call.session.text(credited.empty() ? "reqfilled.nocredit" : "reqfilled.credited", values));
    }
    return reply;
}

Requests::Fill Requests::check(const std::string &directory) {
    Fill fill;
    std::vector<std::string> directories{directory};
    for (size_t i = 0; i < directories.size(); i++) {
        for (const Entry &entry : _master.vfs.list(directories[i])) {
            if (entry.isDirectory()) {
                directories.push_back(entry.path);
            } else if (hasData(entry)) {
                fill.files.push_back(entry);
            }
        }
        checkSfv(directories[i], fill);
    }
    return fill;
}

void Requests::checkSfv(const std::string &directory, Fill &fill) {
    std::vector<Entry> files = _master.vfs.list(directory);
    std::erase_if(files, [](const Entry &file) { return !file.isFile(); });
    auto report = [&](Fill::SfvDirectory::Problem problem, int present = 0, int total = 0) {
        fill.hasSfv = true;
        fill.isReadable &= problem == Fill::SfvDirectory::Incomplete;
        if (!fill.problem) {
            fill.problem = {directory, problem, present, total};
        }
    };
    bool hasSfv = false;
    std::string ignored;
    for (const Entry &file : files) {
        if (!hasExtension(file.name, ".sfv")) {
            continue;
        }
        if (hasData(file)) {
            hasSfv = true;
            continue;
        }
        std::string why = whyIgnored(files, file.user, nullptr);
        if (why.empty()) {
            report(Fill::SfvDirectory::Pending);
            return;
        }
        ignored = ignored.empty() ? why : ignored;
    }
    if (!hasSfv) {
        if (!ignored.empty()) {
            fill.ignored.emplace_back(directory, ignored);
        }
        return;
    }
    std::optional<Sfv> sfv;
    try {
        sfv = _releases.sfv(directory);
    } catch (const std::runtime_error &e) {
        logWarn("The .sfv in " + directory + ": " + e.what());
    }
    if (!sfv) {
        report(Fill::SfvDirectory::Unreadable);
        return;
    }
    auto file = std::find_if(files.begin(), files.end(),
                             [&](const Entry &f) { return equalsIgnoreCase(f.name, sfv->fileName); });
    if (std::string why = whyIgnored(files, file == files.end() ? "" : file->user, &*sfv); !why.empty()) {
        fill.ignored.emplace_back(directory, why);
        return;
    }
    fill.hasSfv = true;
    int present = 0;
    for (const Entry &entry : files) {
        auto line = sfv->entries.find(entry.name);
        if (line != sfv->entries.end() && hasData(entry) && entry.checksum != 0 && entry.checksum == line->second) {
            present++;
            fill.verified.insert(entry.path);
        }
    }
    if (present < sfv->total()) {
        report(Fill::SfvDirectory::Incomplete, present, sfv->total());
    }
}

/**
 * An .sfv counts when who uploaded it has also uploaded most of the files that it lists, and of the directory. Without
 * the .sfv: one that is still being uploaded. Empty when it counts.
 */
std::string Requests::whyIgnored(const std::vector<Entry> &files, const std::string &owner, const Sfv *sfv) {
    int64_t all = 0, ownOfAll = 0, listed = 0, ownOfListed = 0;
    for (const Entry &file : files) {
        if (!hasData(file) || hasExtension(file.name, ".sfv")) {
            continue;
        }
        int64_t own = file.user == owner ? file.size : 0;
        all += file.size;
        ownOfAll += own;
        if (sfv && sfv->entries.count(file.name)) {
            listed += file.size;
            ownOfListed += own;
        }
    }
    if (!sfv && all == 0) {
        return "";
    }
    if (!mayBeUser(owner)) {
        return "unknownowner";
    }
    if (sfv && listed == 0) {
        return "nothingpresent";
    }
    bool isMost = ownOfAll > all - ownOfAll && (!sfv || ownOfListed > listed - ownOfListed);
    return isMost ? "" : sfv ? "notuploader" : "pendingnotuploader";
}

std::vector<std::string> Requests::uploaders(const Fill &fill, int64_t minimum, int64_t &total) const {
    std::vector<std::pair<std::string, int64_t>> shares; // in the order of the files
    for (const Entry &file : fill.files) {
        if (fill.hasSfv && fill.isReadable && !fill.verified.count(file.path)) {
            continue;
        }
        total += file.size;
        auto share = std::find_if(shares.begin(), shares.end(), [&](const auto &s) { return s.first == file.user; });
        if (share == shares.end()) {
            shares.emplace_back(file.user, file.size);
        } else {
            share->second += file.size;
        }
    }
    std::vector<std::string> names;
    for (const auto &[name, bytes] : shares) {
        std::optional<User> user = _master.accounts.user(name);
        if (bytes >= minimum && user && !user->isDeleted()) {
            names.push_back(name);
        }
    }
    return names;
}

} // namespace drftpd
