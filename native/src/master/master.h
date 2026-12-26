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

#include "accountrules.h"
#include "accounts.h"
#include "commands.h"
#include "connections.h"
#include "files.h"
#include "nukes.h"
#include "permissions.h"
#include "plugins.h"
#include "sections.h"
#include "selection.h"
#include "session.h"
#include "slaves.h"
#include "text.h"
#include "vfs.h"

#include <set>

namespace drftpd {

/** Where a message for IRC goes: the channels of one bot for messages of its type, and what they call the place. */
class Announcer {
public:
    virtual ~Announcer() = default;
    virtual bool hasText(const std::string &key) const = 0;
    /** Of the theme. */
    virtual std::string format(const std::string &key, const Values &values) const = 0;
    /** The same with a text from elsewhere. */
    virtual std::string fill(const std::string &text, Values values) const = 0;
    /** One line after the other. */
    virtual void say(const std::string &text) = 0;
    void say(const std::string &key, Values values);

    std::string section, sectionColor, path; // of the directory that the message is about; path can be a part of it
};

/** Everything together: the site. */
class Master {
public:
    /** Reads the configuration and the data of the site. Throws when something is wrong with it. */
    explicit Master(const Properties &config);
    ~Master();
    Master(const Master &) = delete;

    void start();
    /** Returns after shutdown(). */
    void run();
    /** Tells the users, and ends run(). From any thread. */
    void shutdown(const std::string &message);
    bool isShuttingDown() const { return _shuttingDown; }

    /** Reads the configuration again; the errors. What has an error stays as it was. */
    std::vector<std::string> reload();

    // ---- settings; what is returned stays valid after a reload ----
    std::shared_ptr<const Properties> config() const;
    /** The addresses in master.conf that are not those in use: they need a new start. */
    std::vector<std::string> settingsForRestart() const;
    std::shared_ptr<const Permissions> permissions() const;
    std::shared_ptr<const AccountRules> accountRules() const;
    std::shared_ptr<const Theme> theme() const;
    std::shared_ptr<const Sections> sections() const;
    /** up, down, jobup or jobdown */
    std::shared_ptr<const Selection> selection(const std::string &name) const;
    bool weekStartsOnMonday() const;
    const BindAddresses &addresses() const { return _addresses; }
    const BindAddresses &dataAddresses() const { return _dataAddresses; }

    Accounts accounts;
    Vfs vfs;
    Slaves slaves;
    const Files files;
    Nukes nukes;
    Commands commands;
    Plugins plugins;
    /** For slaveselection-*.conf; plugins add theirs while they load. */
    Selection::Factories selectionFilters = Selection::builtIn();
    /** For control connections and listings; null without a keystore. */
    std::shared_ptr<TlsContext> controlTls, dataTls;
    bool asksForCertificates = false;

    std::vector<std::shared_ptr<Session>> sessions() const;
    /** For the listeners, which run in another thread. */
    void publish(plugin::Event event);
    void later(std::function<void()> task); // in the same thread, after what waits there already

    using Announcement = std::function<void(Announcer &)>;
    /**
     * A message for IRC. The type is that of irc.announce.conf, and the path the directory or file that it is about, or
     * empty. The function runs later, once for each bot that has a channel for it, or never.
     */
    void announce(const std::string &type, const std::string &path, Announcement write);
    /** With the text of the theme that has the name of the type. */
    void announce(const std::string &type, const std::string &path, Values values);
    /** What passes the messages on. Before start(). */
    using Announcing = std::function<void(const std::string &type, const std::string &path, const Announcement &)>;
    void addAnnouncing(Announcing announcing) { _announcing.push_back(std::move(announcing)); }
    bool isAnnouncing() const { return !_announcing.empty(); }

    /** Runs again and again, in the thread of the listeners. Before start(). */
    void every(std::chrono::milliseconds interval, std::function<void()> task);
    /** Runs in that thread at the end of a day, week or month, while the users still have its counters. */
    void whenPeriodEnds(std::function<void(TransferCounts::Period)> task) { _periodTasks.push_back(std::move(task)); }

private:
    struct Settings {
        std::shared_ptr<const Properties> config;
        std::shared_ptr<const Permissions> permissions;
        std::shared_ptr<const AccountRules> accountRules;
        std::shared_ptr<const Theme> theme;
        std::shared_ptr<const Sections> sections;
        std::map<std::string, std::shared_ptr<const Selection>> selections;
    };
    struct Timer {
        std::chrono::milliseconds interval;
        std::function<void()> task;
        Clock::time_point next;
    };
    /** What plugins need to load, and what needs the plugins. */
    enum class Part { BeforePlugins, AfterPlugins };
    std::vector<std::string> loadSettings(Part part, bool isStart); // the errors; throws at the start
    void welcome(Fd fd, const Address &from);
    void eventLoop();
    void checkHour();
    std::vector<std::function<void(TransferCounts::Period)>> _periodTasks;

    const BindAddresses _addresses, _dataAddresses;
    mutable std::mutex _mutex;
    Settings _settings;
    std::set<std::shared_ptr<Session>> _sessions;
    uint64_t _lastSession = 0;
    std::string _shutdownMessage;
    std::condition_variable _changed; // the sessions, or the state of the master
    std::atomic<bool> _shuttingDown{false};
    Listeners _listeners;

    std::mutex _eventMutex;
    std::condition_variable _eventWake;
    std::deque<std::function<void()>> _tasks;
    std::vector<Announcing> _announcing;
    std::vector<Timer> _timers;
    bool _eventsEnd = false;
    int64_t _lastHour;
    std::thread _eventThread, _reader;
};

} // namespace drftpd
