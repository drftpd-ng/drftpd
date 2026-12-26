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
#include "plugins.h"

#include "master.h"

#include <cstring>
#include <dlfcn.h>
#include <filesystem>

namespace drftpd {

namespace {

plugin::File fileOf(const Entry &e) {
    plugin::File file;
    file.type = e.isDirectory() ? plugin::File::Directory : e.isLink() ? plugin::File::Link : plugin::File::Regular;
    file.path = e.path;
    file.name = e.name;
    file.owner = e.user;
    file.group = e.group;
    file.target = e.target;
    file.size = e.size;
    file.modified = e.lastModified;
    file.checksum = uint32_t(e.checksum);
    file.slaves = e.slaves;
    file.uploading = e.uploading;
    return file;
}

Entry entryOf(const plugin::File &f) {
    Entry entry;
    entry.type = f.type == plugin::File::Directory ? Entry::Directory
            : f.type == plugin::File::Link ? Entry::Link : Entry::File;
    entry.path = f.path;
    entry.name = f.name;
    entry.user = f.owner.empty() ? "drftpd" : f.owner;
    entry.group = f.group.empty() ? "drftpd" : f.group;
    entry.target = f.target;
    entry.size = f.size;
    entry.lastModified = f.modified;
    entry.checksum = f.checksum;
    entry.slaves = f.slaves;
    return entry;
}

plugin::User userOf(const User &u) {
    plugin::User user;
    user.name = u.name;
    user.group = u.group;
    user.groups = u.groups;
    user.credits = u.credits;
    user.uploaded = u.uploaded.bytes[TransferCounts::All];
    user.downloaded = u.downloaded.bytes[TransferCounts::All];
    user.ratio = u.ratio();
    user.siteop = u.isAdmin();
    user.deleted = u.isDeleted();
    return user;
}

/** Runs it, and turns the errors of the master into those that plugins know. */
template<typename F> auto translated(F f) {
    try {
        return f();
    } catch (const VfsError &e) {
        throw plugin::Error(e.kind == VfsError::NotFound ? plugin::Error::NotFound
                : e.kind == VfsError::Exists ? plugin::Error::Exists : plugin::Error::Invalid, e.what());
    } catch (const SlaveUnavailable &e) {
        throw plugin::Error(plugin::Error::Unavailable, e.what());
    }
}

} // namespace

class Plugins::HostOf final : public plugin::Host {
public:
    HostOf(Master &master, std::string name) : _master(master), _name(std::move(name)) {}

    void addCommand(const std::string &name, Command command) override {
        _master.commands.add(name, [command = std::move(command)](Call &call) -> std::optional<Reply> {
            return command(call.request());
        });
    }

    void before(const std::string &command, std::function<std::optional<Reply>(const plugin::Request &)> hook,
                int priority) override {
        _master.commands.before(command, priority,
                                [hook = std::move(hook)](Call &call) { return hook(call.request()); });
    }

    void after(const std::string &command, std::function<void(const plugin::Request &, Reply &)> hook,
               int priority) override {
        _master.commands.after(command, priority,
                               [hook = std::move(hook)](Call &call, Reply &reply) { hook(call.request(), reply); });
    }

    void listen(std::function<void(const plugin::Event &)> listener) override {
        listeners.push_back(std::move(listener));
    }

    void every(std::chrono::milliseconds interval, std::function<void()> task) override {
        _master.every(interval, std::move(task));
    }

    void addToListings(std::function<std::vector<plugin::File>(const std::string &, const std::vector<plugin::File> &)>
                               lister) override {
        listers.push_back(std::move(lister));
    }

    std::map<std::string, std::string> settings(const std::string &name) override {
        try {
            return Properties::loadConfig("plugins/" + name + ".conf").all();
        } catch (const std::exception &e) {
            throw plugin::Error(plugin::Error::NotFound, e.what());
        }
    }

    std::string text(const std::string &key, const std::map<std::string, std::string> &values,
                     const std::string &user) override {
        Values all = values;
        all.merge(Session::values(user.empty() ? std::nullopt : _master.accounts.user(user)));
        return _master.theme()->format(key, all);
    }

    void announce(const std::string &type, const std::string &path,
                  const std::map<std::string, std::string> &values) override {
        _master.announce(type, path, values);
    }

    void log(plugin::Level level, const std::string &message) override {
        LogLevel to = level == plugin::Level::Debug ? LogLevel::Debug : level == plugin::Level::Info ? LogLevel::Info
                : level == plugin::Level::Warn ? LogLevel::Warn : LogLevel::Error;
        if (logEnabled(to)) {
            logWrite(to, "[" + _name + "] " + message);
        }
    }

    std::optional<plugin::File> find(const std::string &path) override {
        std::optional<Entry> entry = _master.vfs.find(path);
        return entry ? std::optional(fileOf(*entry)) : std::nullopt;
    }

    std::vector<plugin::File> list(const std::string &path) override {
        return translated([&] {
            std::vector<plugin::File> files;
            for (const Entry &entry : _master.vfs.list(path)) {
                files.push_back(fileOf(entry));
            }
            return files;
        });
    }

    bool allows(const std::string &name, plugin::Action action, const std::string &path) override {
        std::optional<User> user = _master.accounts.user(name);
        if (!user) {
            return false;
        }
        std::optional<Entry> entry = _master.vfs.find(path);
        bool own = entry && entry->user == name;
        std::string type;
        switch (action) {
            case plugin::Action::Upload: type = "upload"; break;
            case plugin::Action::Download: type = "download"; break;
            case plugin::Action::MakeDirectory: type = "makedir"; break;
            case plugin::Action::Delete: type = own ? "deleteown" : "delete"; break;
            case plugin::Action::Rename: type = own ? "renameown" : "rename"; break;
        }
        bool isDirectory = entry ? entry->isDirectory() : action == plugin::Action::MakeDirectory;
        return !_master.files.isHidden(*user, path, isDirectory)
                && _master.permissions()->check(type, *user, _master.accounts, path, isDirectory);
    }

    bool isHidden(const std::string &name, const std::string &path) override {
        std::optional<User> user = _master.accounts.user(name);
        std::optional<Entry> entry = _master.vfs.find(path);
        return !user || _master.files.isHidden(*user, path, entry && entry->isDirectory());
    }

    void makeDirectory(const std::string &path, const std::string &user, const std::string &group) override {
        translated([&] { _master.vfs.createDirectory(path, user, group); });
    }

    void makeLink(const std::string &path, const std::string &target, const std::string &user,
                  const std::string &group) override {
        translated([&] { _master.vfs.createLink(path, target, user, group); });
    }

    void remove(const std::string &path) override {
        translated([&] { _master.files.remove(_master.vfs.get(path)); });
    }

    void rename(const std::string &from, const std::string &to) override {
        translated([&] { _master.files.move(_master.vfs.get(from), to); });
    }

    std::optional<std::string> data(const std::string &path, const std::string &key) override {
        return translated([&]() -> std::optional<std::string> {
            std::optional<Json> value = _master.vfs.metadata(path, owner(), key);
            return value ? std::optional(value->text()) : std::nullopt;
        });
    }

    void setData(const std::string &path, const std::string &key, std::optional<std::string> value) override {
        translated([&] {
            _master.vfs.setMetadata(path, owner(), key, value ? std::optional(Json(*value)) : std::nullopt);
        });
    }

    std::optional<plugin::User> user(const std::string &name) override {
        std::optional<User> user = _master.accounts.user(name);
        return user ? std::optional(userOf(*user)) : std::nullopt;
    }

    std::vector<plugin::User> users() override {
        std::vector<plugin::User> users;
        for (const User &user : _master.accounts.users()) {
            users.push_back(userOf(user));
        }
        return users;
    }

    void addCredits(const std::string &name, int64_t bytes) override {
        change(name, [&](User &user) { user.credits += bytes; });
    }

    std::optional<std::string> userData(const std::string &name, const std::string &key) override {
        std::optional<User> user = _master.accounts.user(name);
        const Json *value = user ? user->data.find(owner(), key) : nullptr;
        return value ? std::optional(value->text()) : std::nullopt;
    }

    void setUserData(const std::string &name, const std::string &key, std::optional<std::string> value) override {
        change(name, [&](User &user) {
            if (value) {
                user.data.set(owner(), key, Json(*value));
            } else {
                user.data.remove(owner(), key);
            }
        });
    }

    std::vector<plugin::Slave> slaves() override {
        std::vector<plugin::Slave> slaves;
        for (const SlavePtr &s : _master.slaves.all()) {
            SlaveStatus status = s->status().value_or(SlaveStatus());
            slaves.push_back({s->name(), s->isAvailable(), s->isRemerging(), status.free, status.total, status.uploads,
                              status.downloads});
        }
        return slaves;
    }

    std::vector<std::function<void(const plugin::Event &)>> listeners;
    std::vector<std::function<std::vector<plugin::File>(const std::string &, const std::vector<plugin::File> &)>>
            listers;

private:
    std::string owner() const { return "plugin." + _name; }
    void change(const std::string &name, const std::function<void(User &)> &f) {
        if (!_master.accounts.update(name, f)) {
            throw plugin::Error(plugin::Error::NotFound, "There is no user " + name);
        }
    }

    Master &_master;
    const std::string _name;
};

struct Plugins::Loaded {
    std::string name, version;
    std::unique_ptr<HostOf> host;
    std::unique_ptr<plugin::Plugin> plugin; // its library stays loaded: other threads may still be in it
};

Plugins::Plugins(Master &master) : _master(master) {}
Plugins::~Plugins() = default;

void Plugins::load(const std::vector<std::string> &names) {
    for (const std::string &name : names) {
        if (name.empty() || name.find('/') != std::string::npos) {
            throw std::runtime_error("Invalid name of a plugin in plugins.conf: " + name);
        }
        std::string file = std::filesystem::absolute("plugins/" + name + ".so").string();
        auto fail = [&](const std::string &why) {
            throw std::runtime_error("Cannot load the plugin " + name + " (" + file + "): " + why);
        };
        void *library = dlopen(file.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!library) {
            fail(dlerror());
        }
        auto describe = reinterpret_cast<const plugin::Descriptor *(*)()>(dlsym(library, "drftpd_plugin"));
        if (!describe) {
            fail("it has no DRFTPD_PLUGIN(...)");
        }
        const plugin::Descriptor *descriptor = describe();
        if (descriptor->apiVersion != plugin::API_VERSION) {
            fail("it was made for version " + std::to_string(descriptor->apiVersion) + " of the plugin interface, but "
                    "this master has " + std::to_string(plugin::API_VERSION) + ": compile it again");
        }
        if (strcmp(descriptor->build, DRFTPD_PLUGIN_BUILD) != 0) {
            fail(std::string("it was compiled for ") + descriptor->build + ", but the master for "
                    DRFTPD_PLUGIN_BUILD);
        }
        auto loaded = std::make_unique<Loaded>();
        loaded->name = descriptor->name;
        loaded->version = descriptor->version;
        loaded->plugin.reset(descriptor->create());
        start(std::move(loaded));
    }
}

void Plugins::add(std::unique_ptr<plugin::Plugin> plugin, const std::string &name) {
    auto loaded = std::make_unique<Loaded>();
    loaded->name = name;
    loaded->plugin = std::move(plugin);
    start(std::move(loaded));
}

void Plugins::start(std::unique_ptr<Loaded> loaded) {
    loaded->host = std::make_unique<HostOf>(_master, loaded->name);
    try {
        loaded->plugin->load(*loaded->host);
    } catch (const std::exception &e) {
        throw std::runtime_error("The plugin " + loaded->name + " does not start: " + e.what());
    }
    logInfo("Loaded the plugin " + loaded->name + (loaded->version.empty() ? "" : " " + loaded->version));
    _loaded.push_back(std::move(loaded));
}

std::vector<std::string> Plugins::reload() {
    std::vector<std::string> errors;
    for (const auto &loaded : _loaded) {
        try {
            loaded->plugin->reload();
        } catch (const std::exception &e) {
            logError("The plugin " + loaded->name + " could not reload: " + e.what());
            errors.push_back("Plugin " + loaded->name + ": " + e.what());
        }
    }
    return errors;
}

void Plugins::unload() {
    for (auto it = _loaded.rbegin(); it != _loaded.rend(); ++it) {
        try {
            (*it)->plugin->unload();
        } catch (const std::exception &e) {
            logError("The plugin " + (*it)->name + " could not end: " + e.what());
        }
    }
}

std::vector<std::string> Plugins::names() const {
    std::vector<std::string> names;
    for (const auto &loaded : _loaded) {
        names.push_back(loaded->name + (loaded->version.empty() ? "" : " " + loaded->version));
    }
    return names;
}

void Plugins::publish(const plugin::Event &event) const {
    for (const auto &loaded : _loaded) {
        for (const auto &listener : loaded->host->listeners) {
            try {
                listener(event);
            } catch (const std::exception &e) {
                logError("The plugin " + loaded->name + " failed with an event: " + e.what());
            }
        }
    }
}

std::vector<Entry> Plugins::listingEntries(const std::string &path, const std::vector<Entry> &content) const {
    std::vector<Entry> entries;
    std::vector<plugin::File> files;
    for (const auto &loaded : _loaded) {
        for (const auto &lister : loaded->host->listers) {
            if (files.empty()) {
                for (const Entry &entry : content) {
                    files.push_back(fileOf(entry));
                }
            }
            try {
                for (const plugin::File &file : lister(path, files)) {
                    entries.push_back(entryOf(file));
                }
            } catch (const std::exception &e) {
                logError("The plugin " + loaded->name + " failed with a listing: " + e.what());
            }
        }
    }
    return entries;
}

} // namespace drftpd
