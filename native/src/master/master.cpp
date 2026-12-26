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

#include "doctor.h"

#include "../plugins/bundled.h"

#include <algorithm>
#include <ctime>
#include <filesystem>

namespace drftpd {

namespace {

int64_t commitDelay(const Properties &config) {
    try {
        return std::clamp<int64_t>(parseLong(trim(config.get("disk.commit.delay", "10000"))), 0, 3600000);
    } catch (const std::invalid_argument &) {
        logWarn("disk.commit.delay in master.conf is not a number, using 10000");
        return 10000;
    }
}

PasswordFormat configuredFormat() {
    return passwordFormat(Properties::loadConfig("encryptedbeanuser.conf").get("passcrypt", "bcrypt"));
}

int64_t currentHour() {
    time_t now = time(nullptr);
    tm local{};
    localtime_r(&now, &local);
    return (now + local.tm_gmtoff) / 3600;
}

} // namespace

Master::Master(const Properties &config)
    : accounts("userdata", configuredFormat(), commitDelay(config)),
      vfs("userdata/vfs", commitDelay(config)), slaves("userdata", vfs, config), files(*this), nukes(*this, "userdata"), plugins(*this),
      _addresses(BindAddresses::resolve(config, "master.ip")),
      _dataAddresses(BindAddresses::resolveRole(config, "master.data.ip", _addresses)), _lastHour(currentHour()) {
    _settings.config = std::make_shared<Properties>(config);
    addFileCommands(commands);
    addTransferCommands(commands);
    addListCommands(commands);
    addLoginCommands(commands);
    addSiteCommands(commands);
    addUserCommands(commands);
    addSlaveCommands(commands);
    addNukeCommands(commands);
    addStatsCommands(commands);
    addStatusCommands(commands);
    addAccountRuleCommands(commands);
    addDoctorCommands(commands);
    selectionFilters["monthlytraffic"] = Selection::monthlyTraffic(
            [this](const std::string &slave, bool isReached, const std::string &message) {
        announce("slavequota", "", [=](Announcer &to) {
            to.say(isReached ? "slavequota.limit" : "slavequota.warn", {{"slave", slave}, {"message", message}});
        });
    });

    std::string clients = trim(config.get("ssl.client_auth", "none"));
    if (!equalsIgnoreCase(clients, "none") && !equalsIgnoreCase(clients, "want") && !equalsIgnoreCase(clients, "need")
            && !clients.empty()) {
        throw std::runtime_error("ssl.client_auth in master.conf is '" + clients + "', expected none, want or need");
    }
    TlsContext::checkDataSettings(config);
    try {
        dataTls = TlsContext::forData(config);
        controlTls = TlsContext::forData(config);
        if (equalsIgnoreCase(clients, "want") || equalsIgnoreCase(clients, "need")) {
            controlTls->askForCertificate(equalsIgnoreCase(clients, "need"));
            asksForCertificates = true;
        }
    } catch (const std::exception &e) {
        dataTls = controlTls = nullptr;
        logError(std::string("No TLS for FTP clients: ") + e.what());
    }

    slaves.whenSomethingHappens([this](const SlaveEvent &e) {
        plugin::Event event{e.type == SlaveEvent::Online ? plugin::Event::SlaveOnline
                : e.type == SlaveEvent::Offline ? plugin::Event::SlaveOffline : plugin::Event::SlaveMessage};
        event.slave = e.slave;
        event.text = e.text;
        publish(event);
        Values values{{"slave", e.slave}, {"message", e.text}};
        if (SlavePtr slave = slaves.find(e.slave); slave && e.type == SlaveEvent::Online) {
            values.merge(statusValues(*this, slave->status().value_or(SlaveStatus())));
        }
        announce(e.type == SlaveEvent::Online ? "addslave" : e.type == SlaveEvent::Offline ? "delslave" : "msgslave", "",
                 std::move(values));
    });
}

Master::~Master() {
    vfs.stopReading();
    if (_reader.joinable()) {
        _reader.join();
    }
    _listeners.stop();
    for (const auto &session : sessions()) {
        session->stop("Shutdown");
    }
    {
        std::unique_lock lock(_mutex);
        _changed.wait(lock, [&] { return _sessions.empty(); });
    }
    slaves.stop(false);
    {
        std::lock_guard lock(_eventMutex);
        _eventsEnd = true;
    }
    _eventWake.notify_all();
    if (_eventThread.joinable()) {
        _eventThread.join();
    }
    plugins.unload();
    accounts.flush();
    slaves.save();
    vfs.flush();
}

std::vector<std::string> Master::loadSettings(Part part, bool isStart) {
    std::vector<std::string> errors;
    auto attempt = [&](const std::string &what, const std::function<void()> &load) {
        try {
            load();
        } catch (const std::exception &e) {
            if (isStart) {
                throw;
            }
            logError(what + " stays as it was: " + e.what());
            errors.push_back(what + ": " + e.what());
        }
    };
    auto store = [&](auto Settings::*part, auto value) {
        std::lock_guard lock(_mutex);
        _settings.*part = value;
    };
    if (part == Part::AfterPlugins) {
        attempt("The choice of a slave", [&] {
            std::map<std::string, std::shared_ptr<const Selection>> selections;
            for (const char *name : {"up", "down", "jobup", "jobdown"}) {
                selections[name] = std::make_shared<Selection>(
                        Properties::loadConfig("slaveselection-" + std::string(name) + ".conf"), selectionFilters);
            }
            store(&Settings::selections, selections);
        });
        attempt("The commands", [&] { commands.configure(loadCommandBlocks(configPath("commands/ftp"))); });
        return errors;
    }
    attempt("master.conf", [&] {
        store(&Settings::config, std::make_shared<Properties>(Properties::loadConfig("master.conf")));
    });
    attempt("perms.conf", [&] { store(&Settings::permissions, Permissions::load()); });
    attempt("The rules for accounts", [&] { store(&Settings::accountRules, AccountRules::load()); });
    attempt("The theme", [&] { store(&Settings::theme, std::make_shared<Theme>(configPath("themes/ftp"))); });
    attempt("sections.conf", [&] { store(&Settings::sections, Sections::load(*config())); });
    attempt("encryptedbeanuser.conf", [&] { accounts.setPasswordFormat(configuredFormat()); });
    return errors;
}

void Master::start() {
    loadSettings(Part::BeforePlugins, true);
    addBundledPlugins(*this);
    plugins.load(std::filesystem::exists(configPath("plugins.conf"))
            ? Properties::loadConfig("plugins.conf").list("plugin") : std::vector<std::string>());
    loadSettings(Part::AfterPlugins, true);
    if (accounts.users().empty()) { // a new site: the same account as always
        logWarn("There are no users yet: creating drftpd, with the password drftpd, for 127.0.0.1");
        if (!accounts.group("siteop")) {
            accounts.createGroup("siteop");
        }
        accounts.createUser("drftpd", "siteop", "drftpd");
        accounts.update("drftpd", [](User &u) {
            u.masks = {HostMask::parse("*@127.0.0.1"), HostMask::parse("*@::1")};
        });
    }
    sections()->makeDirectories(vfs);
    every(std::chrono::seconds(1), [this] { sections()->makeDirectories(vfs); });
    _eventThread = std::thread([this] { eventLoop(); });
    _reader = std::thread([this] { vfs.readAll(); });
    slaves.start();
    auto config = this->config();
    std::string port = trim(config->require("master.port"));
    try {
        _listeners.start(_addresses, int(parseLong(port)), "FTP clients",
                         [this](Fd fd, const Address &from) { welcome(std::move(fd), from); });
    } catch (const std::invalid_argument &) {
        throw std::runtime_error("master.port in master.conf is not a number: " + port);
    }
}

void Master::run() {
    std::unique_lock lock(_mutex);
    _changed.wait(lock, [&] { return _shuttingDown.load(); });
}

void Master::shutdown(const std::string &message) {
    logInfo("Shutting down: " + message);
    plugin::Event event{plugin::Event::Shutdown};
    event.text = message;
    publish(event);
    for (const auto &session : sessions()) {
        session->stop(message);
    }
    {
        std::lock_guard lock(_mutex);
        _shutdownMessage = message;
        _shuttingDown = true;
    }
    _changed.notify_all();
}

std::vector<std::string> Master::reload() {
    std::vector<std::string> errors;
    for (const auto &more : {loadSettings(Part::BeforePlugins, false), plugins.reload(),
                             loadSettings(Part::AfterPlugins, false)}) {
        errors.insert(errors.end(), more.begin(), more.end());
    }
    publish({plugin::Event::Reload});
    return errors;
}

// ---- settings ----

std::shared_ptr<const Properties> Master::config() const {
    std::lock_guard lock(_mutex);
    return _settings.config;
}

std::vector<std::string> Master::settingsForRestart() const {
    auto config = this->config();
    std::vector<std::string> changed;
    try {
        BindAddresses own = BindAddresses::resolve(*config, "master.ip");
        if (own.text() != _addresses.text()) {
            changed.push_back("master.ip");
        }
        if (BindAddresses::resolveRole(*config, "master.slave.ip", own).text() != slaves.addresses().text()) {
            changed.push_back("master.slave.ip");
        }
        if (BindAddresses::resolveRole(*config, "master.data.ip", own).text() != _dataAddresses.text()) {
            changed.push_back("master.data.ip");
        }
    } catch (const std::runtime_error &e) {
        logDebug(std::string("The addresses can not be compared: ") + e.what());
    }
    return changed;
}

std::shared_ptr<const AccountRules> Master::accountRules() const {
    std::lock_guard lock(_mutex);
    return _settings.accountRules;
}

std::shared_ptr<const Permissions> Master::permissions() const {
    std::lock_guard lock(_mutex);
    return _settings.permissions;
}

std::shared_ptr<const Sections> Master::sections() const {
    std::lock_guard lock(_mutex);
    return _settings.sections;
}

std::shared_ptr<const Theme> Master::theme() const {
    std::lock_guard lock(_mutex);
    return _settings.theme;
}

std::shared_ptr<const Selection> Master::selection(const std::string &name) const {
    std::lock_guard lock(_mutex);
    auto it = _settings.selections.find(name);
    return it == _settings.selections.end() ? nullptr : it->second;
}

bool Master::weekStartsOnMonday() const {
    return config()->isTrue("european.cal", false);
}

// ---- connections ----

std::vector<std::shared_ptr<Session>> Master::sessions() const {
    std::lock_guard lock(_mutex);
    std::vector<std::shared_ptr<Session>> all(_sessions.begin(), _sessions.end());
    std::sort(all.begin(), all.end(), [](const auto &a, const auto &b) { return a->id < b->id; });
    return all;
}

void Master::welcome(Fd fd, const Address &from) {
    auto permissions = this->permissions();
    bool isBouncer = std::find(permissions->bouncers.begin(), permissions->bouncers.end(), from)
            != permissions->bouncers.end();
    auto refuse = [&](const std::string &message) {
        std::string reply = "421 " + message + "\r\n";
        (void) !::send(fd.get(), reply.data(), reply.size(), MSG_NOSIGNAL);
    };
    std::unique_lock lock(_mutex);
    if (_shuttingDown) {
        lock.unlock();
        refuse(_shutdownMessage);
        return;
    }
    if (_sessions.size() >= size_t(permissions->maxUsers) + size_t(permissions->maxExempt)) {
        lock.unlock();
        bool ignored;
        if (isBouncer || accounts.knowsAddress(from, ignored)) {
            refuse("Connection closing");
        }
        return;
    }
    uint64_t id = ++_lastSession;
    lock.unlock();
    auto session = std::make_shared<Session>(*this, id, std::move(fd), from, isBouncer);
    lock.lock();
    _sessions.insert(session);
    try {
        std::thread([this, session = std::move(session)]() mutable {
            session->run();
            std::lock_guard lock(_mutex);
            _sessions.erase(session);
            session.reset();
            _changed.notify_all();
        }).detach();
    } catch (const std::system_error &e) {
        std::erase_if(_sessions, [&](const auto &s) { return s->id == id; });
        throw;
    }
}

// ---- events ----

void Master::later(std::function<void()> task) {
    {
        std::lock_guard lock(_eventMutex);
        _tasks.push_back(std::move(task));
    }
    _eventWake.notify_one();
}

void Master::publish(plugin::Event event) {
    later([this, event = std::move(event)] { plugins.publish(event); });
}

void Announcer::say(const std::string &key, Values values) {
    values.insert({{"section", section}, {"sectioncolor", sectionColor}, {"path", path}});
    say(format(key, values));
}

void Master::announce(const std::string &type, const std::string &path, Announcement write) {
    if (isAnnouncing()) {
        later([this, type, path, write = std::move(write)] {
            for (const Announcing &announcing : _announcing) {
                announcing(type, path, write);
            }
        });
    }
}

void Master::announce(const std::string &type, const std::string &path, Values values) {
    announce(type, path, [type, values = std::move(values)](Announcer &to) { to.say(type, values); });
}

void Master::every(std::chrono::milliseconds interval, std::function<void()> task) {
    interval = std::max(interval, std::chrono::milliseconds(10));
    _timers.push_back({interval, std::move(task), Clock::now() + interval});
}

void Master::checkHour() {
    int64_t hour = currentHour();
    if (hour == _lastHour) {
        return;
    }
    bool isLater = hour > _lastHour; // not when the clock was set back
    _lastHour = hour;
    if (isLater) {
        time_t now = time(nullptr);
        tm local{};
        localtime_r(&now, &local);
        if (local.tm_hour == 0) {
            accountRules()->treatExpired(accounts);
        }
        for (TransferCounts::Period period : Accounts::endedPeriods(local, weekStartsOnMonday())) {
            for (const auto &task : _periodTasks) {
                try {
                    task(period);
                } catch (const std::exception &e) {
                    logError(std::string("A task at the end of a period failed: ") + e.what());
                }
            }
        }
        accounts.newHour(local, weekStartsOnMonday());
        slaves.newHour(local, weekStartsOnMonday());
        plugins.publish({plugin::Event::NewHour});
    }
}

void Master::eventLoop() {
    std::unique_lock lock(_eventMutex);
    while (!_eventsEnd || !_tasks.empty()) {
        auto next = Clock::now() + std::chrono::seconds(1);
        for (const Timer &timer : _timers) {
            next = std::min(next, timer.next);
        }
        _eventWake.wait_until(lock, next, [&] { return _eventsEnd || !_tasks.empty(); });
        auto tasks = std::exchange(_tasks, {});
        lock.unlock();
        for (const auto &task : tasks) {
            try {
                task();
            } catch (const std::exception &e) {
                logError(std::string("A task failed: ") + e.what());
            }
        }
        checkHour();
        for (Timer &timer : _timers) {
            if (Clock::now() >= timer.next) {
                try {
                    timer.task();
                } catch (const std::exception &e) {
                    logError(std::string("A regular task failed: ") + e.what());
                }
                timer.next = Clock::now() + timer.interval;
            }
        }
        lock.lock();
    }
}

} // namespace drftpd
