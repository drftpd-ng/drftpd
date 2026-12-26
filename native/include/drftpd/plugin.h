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
#pragma once

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <functional>
#include <map>
#include <optional>
#include <stdexcept>
#include <string>
#include <vector>

/**
 * What a plugin of the DrFTPD master sees of it. This header needs nothing else of DrFTPD.
 *
 *     class Hello : public drftpd::plugin::Plugin {
 *         void load(Host &host) override {
 *             host.addCommand("hello", [](const Request &r) { return Reply(200, "Hello " + r.user); });
 *         }
 *     };
 *     DRFTPD_PLUGIN(Hello, "hello", "1.0")
 *
 * docs in native/README.md, a complete example in native/plugins/example.cpp.
 */
namespace drftpd::plugin {

/** Grows by one with each change after which plugins have to be compiled again. */
inline constexpr int API_VERSION = 1;

/** The answer to a command: "200- line" for each of the lines, then "200 text". */
struct Reply {
    int code = 200;
    std::string text;
    std::vector<std::string> lines;

    Reply(int code, std::string text = "") : code(code), text(std::move(text)) {}
    Reply &add(const std::string &line) {
        lines.push_back(line);
        return *this;
    }
};

struct Request {
    std::string command;   // in upper case: "SITE NUKE"
    std::string argument;  // empty when there was none
    std::string user;      // empty before the login
    std::string directory; // the current one
    std::map<std::string, std::string> settings; // the block of the command in config/commands

    std::vector<std::string> words() const {
        std::vector<std::string> result;
        for (size_t pos = 0; (pos = argument.find_first_not_of(' ', pos)) != std::string::npos;) {
            size_t end = std::min(argument.find(' ', pos), argument.size());
            result.push_back(argument.substr(pos, end - pos));
            pos = end;
        }
        return result;
    }
};

/** Thrown by a command for "501 Syntax error", followed by help.specific of the command. */
struct ImproperUsage {};

/** What a function of the host throws when it could not do it. */
struct Error : std::runtime_error {
    enum Kind { NotFound, Exists, Denied, Unavailable, Invalid };
    Error(Kind kind, const std::string &message) : std::runtime_error(message), kind(kind) {}
    Kind kind;
};

struct File {
    enum Type { Regular, Directory, Link } type = Regular;
    std::string path, name, owner, group;
    std::string target; // Link
    int64_t size = 0;
    int64_t modified = 0; // milliseconds since 1970, as all times here
    uint32_t checksum = 0; // CRC-32; 0 when it is not known
    std::vector<std::string> slaves; // Regular
    bool uploading = false;
};

struct User {
    std::string name, group;
    std::vector<std::string> groups; // the others
    int64_t credits = 0, uploaded = 0, downloaded = 0; // bytes
    double ratio = 0;
    bool siteop = false, deleted = false;
};

struct Slave {
    std::string name;
    bool online = false, remerging = false;
    int64_t free = 0, total = 0;
    int uploads = 0, downloads = 0;
};

struct Event {
    enum Type {
        Login, Logout,                            // user
        Uploaded, Downloaded,                     // user, path, slave, bytes, millis
        DirectoryCreated, DirectoryRemoved, FileRemoved, // user, path
        Renamed,                                  // user, path, oldPath
        SlaveOnline, SlaveOffline, SlaveMessage,  // slave, text
        NewHour, Reload, Shutdown,                // text for Shutdown
        IrcMessage                                // text, nick, bot, and channel unless it was private
    } type;
    std::string user = {}, path = {}, oldPath = {}, slave = {}, text = {};
    std::string nick = {}, channel = {}, bot = {};
    int64_t bytes = 0, millis = 0;
};

enum class Action { Upload, Download, MakeDirectory, Delete, Rename };
enum class Level { Debug, Info, Warn, Error };

/**
 * The master. A plugin may use it from any thread until unload() returns; the functions of the first part only in
 * load(). Paths are absolute, and text is UTF-8.
 */
class Host {
public:
    // ---- in load() ----

    using Command = std::function<Reply(const Request &)>;
    /** For the commands whose block in config/commands has "handler <name>". */
    virtual void addCommand(const std::string &name, Command command) = 0;
    /**
     * Runs before a command ("STOR", "SITE PRE" or "*" for all of them), in the order of the priorities. A reply
     * denies it. After an exception the command is denied, too.
     */
    virtual void before(const std::string &command, std::function<std::optional<Reply>(const Request &)> hook,
                        int priority = 100) = 0;
    /** Runs after it, and may change the reply. */
    virtual void after(const std::string &command, std::function<void(const Request &, Reply &)> hook,
                       int priority = 100) = 0;
    /** One event after the other, in a thread of their own: a listener does not delay the user. */
    virtual void listen(std::function<void(const Event &)> listener) = 0;
    /** Runs again and again, in the same thread as the listeners. */
    virtual void every(std::chrono::milliseconds interval, std::function<void()> task) = 0;
    /** More entries for the listing of a directory, such as a status bar. Runs for each LIST: be quick. */
    virtual void addToListings(std::function<std::vector<File>(const std::string &path, const std::vector<File> &content)>
                                       lister) = 0;

    // ---- settings and texts ----

    /** config/plugins/<name>.conf, else its .dist; throws Error when there is none. */
    virtual std::map<std::string, std::string> settings(const std::string &name) = 0;
    /** The text of the theme with ${...} filled in. The user, if any, gives ${user}, ${credits} and so on. */
    virtual std::string text(const std::string &key, const std::map<std::string, std::string> &values,
                             const std::string &user = "") = 0;
    /**
     * On IRC, in the channels that irc.announce.conf gives for this type (and this path, if there is one). The text is
     * the one of the theme with the type as its key.
     */
    virtual void announce(const std::string &type, const std::string &path,
                          const std::map<std::string, std::string> &values) = 0;
    virtual void log(Level level, const std::string &message) = 0;

    // ---- files; throw Error ----

    virtual std::optional<File> find(const std::string &path) = 0;
    virtual std::vector<File> list(const std::string &path) = 0;
    /** What perms.conf lets the user do, also with files that do not exist yet. */
    virtual bool allows(const std::string &user, Action action, const std::string &path) = 0;
    /** Whether privpath hides it from the user. */
    virtual bool isHidden(const std::string &user, const std::string &path) = 0;
    // These do not look at perms.conf.
    virtual void makeDirectory(const std::string &path, const std::string &user, const std::string &group) = 0;
    virtual void makeLink(const std::string &path, const std::string &target, const std::string &user,
                          const std::string &group) = 0;
    /** Also from the slaves, and with all that is in it. */
    virtual void remove(const std::string &path) = 0;
    virtual void rename(const std::string &from, const std::string &to) = 0;
    /** Text that the plugin keeps with a file or directory: it moves with it, and goes with it. */
    virtual std::optional<std::string> data(const std::string &path, const std::string &key) = 0;
    virtual void setData(const std::string &path, const std::string &key, std::optional<std::string> value) = 0;

    // ---- users ----

    virtual std::optional<User> user(const std::string &name) = 0;
    virtual std::vector<User> users() = 0;
    virtual void addCredits(const std::string &user, int64_t bytes) = 0; // or takes them, when negative
    virtual std::optional<std::string> userData(const std::string &user, const std::string &key) = 0;
    virtual void setUserData(const std::string &user, const std::string &key, std::optional<std::string> value) = 0;

    // ---- slaves ----

    virtual std::vector<Slave> slaves() = 0;

protected:
    ~Host() = default;
};

class Plugin {
public:
    using Host = plugin::Host;
    using Request = plugin::Request;
    using Reply = plugin::Reply;

    virtual ~Plugin() = default;
    /** When the master starts. An exception stops the start. */
    virtual void load(Host &host) = 0;
    /** After SITE RELOAD: read the settings again. */
    virtual void reload() {}
    /** When the master ends. */
    virtual void unload() {}
};

/** How the master recognizes a plugin that fits. */
struct Descriptor {
    int apiVersion;
    const char *build, *name, *version;
    Plugin *(*create)();
};

// Plugins share C++ objects with the master: both need the same standard library
#if defined(_LIBCPP_VERSION)
#define DRFTPD_PLUGIN_BUILD "libc++ " DRFTPD_PLUGIN_TEXT(_LIBCPP_ABI_VERSION)
#elif defined(_GLIBCXX_USE_CXX11_ABI)
#define DRFTPD_PLUGIN_BUILD "libstdc++ " DRFTPD_PLUGIN_TEXT(__GXX_ABI_VERSION) " " \
    DRFTPD_PLUGIN_TEXT(_GLIBCXX_USE_CXX11_ABI)
#else
#define DRFTPD_PLUGIN_BUILD "unknown"
#endif
#define DRFTPD_PLUGIN_TEXT(x) DRFTPD_PLUGIN_TEXT2(x)
#define DRFTPD_PLUGIN_TEXT2(x) #x

} // namespace drftpd::plugin

/** Once in each plugin, outside of a namespace. The class needs a constructor without arguments. */
#define DRFTPD_PLUGIN(Class, name, version)                                                                      \
    extern "C" __attribute__((visibility("default"))) const drftpd::plugin::Descriptor *drftpd_plugin() {        \
        static const drftpd::plugin::Descriptor descriptor{                                                      \
                drftpd::plugin::API_VERSION, DRFTPD_PLUGIN_BUILD, name, version,                                 \
                []() -> drftpd::plugin::Plugin * { return new Class; }};                                         \
        return &descriptor;                                                                                      \
    }
