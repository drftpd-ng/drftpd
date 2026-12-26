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
#include "dupecheck.h"

#include <algorithm>

namespace drftpd {

// Where 5.0 keeps it: false for a name that may be used again
static const std::string OWNER = "org.drftpd.dupecheck.master.metadata.DupeCheckFileData", KEY = "dupe";

void DupeCheck::load(Host &) {
    reload();
    _master.commands.before("STOR", 10, [this](Call &call) { return check(call, &Settings::files); });
    _master.commands.before("MKD", 10, [this](Call &call) { return check(call, &Settings::directories); });
    _master.commands.add("DupeCheckCommands.doSITE_UNDUPE", [this](Call &call) { return undupe(call); });
}

void DupeCheck::reload() {
    Properties config = Properties::loadConfig("plugins/dupecheck.conf");
    auto settings = std::make_shared<Settings>();
    std::string type = trim(config.get("type", "0")), exempt = trim(config.get("exempt", ""));
    if (type != "0" && type != "1" && type != "2" && type != "3") {
        logError("dupecheck.conf: type is " + type + ", but can only be 0 to 3. Nothing is checked");
        type = "0";
    }
    settings->files = type == "1" || type == "3";
    settings->directories = type == "2" || type == "3";
    if (!exempt.empty()) {
        try {
            settings->exempt = Pattern(exempt);
        } catch (const PatternError &e) {
            logError(std::string("dupecheck.conf: exempt is not valid: ") + e.what());
        }
    }
    std::lock_guard lock(_mutex);
    _settings = settings;
}

std::optional<Reply> DupeCheck::check(Call &call, bool Settings::*isOn) {
    std::shared_ptr<const Settings> settings;
    {
        std::lock_guard lock(_mutex);
        settings = _settings;
    }
    if (call.argument.empty() || !((*settings).*isOn)) {
        return std::nullopt;
    }
    User user = call.account();
    std::string path = resolvePath(call.session.directory(), call.argument), name = nameOf(path);
    if (call.name == "STOR" && _master.vfs.find(path)) {
        return std::nullopt; // the command itself has a better answer
    }
    if ((settings->exempt && settings->exempt->find(lowerCase(name)))
            || !_master.permissions()->checkPath("dupecheck", &user, _master.accounts, call.session.directory())) {
        return std::nullopt;
    }
    std::vector<Entry> entries = _master.vfs.named(name);
    std::erase_if(entries, [this](const Entry &entry) { return isAllowed(entry); });
    if (entries.empty()) {
        return std::nullopt;
    }
    auto visible = std::find_if(entries.begin(), entries.end(), [&](const Entry &entry) {
        return !_master.files.isHidden(user, entry.path, entry.isDirectory());
    });
    return Reply(400, "DUPE: " + (visible == entries.end() ? "this name is already on the site" : visible->path));
}

bool DupeCheck::isAllowed(const Entry &entry) {
    try {
        std::optional<Json> value = _master.vfs.metadata(entry.path, OWNER, KEY);
        return value && !value->isTrue();
    } catch (const VfsError &) { // it is gone
        return true;
    }
}

/** With * and ? for any characters, and for one. */
static bool matchesWildcards(std::string_view pattern, std::string_view name) {
    size_t p = 0, n = 0, star = std::string_view::npos, from = 0;
    while (n < name.size()) {
        if (p < pattern.size() && pattern[p] == '*') {
            star = p++;
            from = n;
        } else if (p < pattern.size() && (pattern[p] == '?' || pattern[p] == name[n])) {
            p++;
            n++;
        } else if (star != std::string_view::npos) {
            p = star + 1;
            n = ++from;
        } else {
            return false;
        }
    }
    return pattern.find_first_not_of('*', p) == std::string_view::npos;
}

Reply DupeCheck::undupe(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.empty()) {
        throw ImproperUsage();
    }
    std::vector<Entry> entries;
    if (words[0].find_first_of("*?") == std::string::npos) {
        entries = _master.vfs.named(words[0]);
    } else {
        _master.files.walk(_master.vfs.get("/"), [&](const Entry &entry) {
            if (!entry.isLink() && entry.path != "/" && matchesWildcards(words[0], entry.name)) {
                entries.push_back(entry);
            }
        });
    }
    Reply reply(200, "Un-Dupe Complete");
    for (const Entry &entry : entries) {
        try {
            _master.vfs.setMetadata(entry.path, OWNER, KEY, Json(false));
            reply.add("Unduped: " + entry.path);
        } catch (const VfsError &) {
            // it is gone
        }
    }
    return reply;
}

} // namespace drftpd
