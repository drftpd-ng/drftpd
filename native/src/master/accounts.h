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

#include "metadata.h"
#include "net.h"
#include "passwords.h"

#include <array>
#include <condition_variable>
#include <functional>
#include <map>
#include <mutex>
#include <optional>
#include <thread>

/** The users and groups, in userdata/users/javabeans and userdata/groups/javabeans. */
namespace drftpd {

struct AccountError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

struct InvalidName : AccountError {
    using AccountError::AccountError;
};

struct HostMask {
    std::string ident, host;

    static HostMask parse(const std::string &text); // ident@host, or host
    std::string text() const { return ident + "@" + host; }
    bool needsIdent() const { return ident != "*"; }
    /** hostName is looked up when a mask needs it, and kept there for the next one. */
    bool matchesHost(const Address &address, std::optional<std::string> &hostName) const;
    bool matchesIdent(const std::string &given) const;
    bool operator==(const HostMask &o) const { return ident == o.ident && host == o.host; }

    static std::vector<HostMask> listFromJson(const Json &json);
    static Json listToJson(const std::vector<HostMask> &masks);
};

/** Bytes, files and milliseconds of the transfers in one direction. */
struct TransferCounts {
    enum Period { All, Month, Week, Day };
    std::array<int64_t, 4> bytes{}, files{}, millis{};

    void add(int64_t moreBytes, int64_t moreFiles, int64_t moreMillis);
    void remove(Period period, int64_t lessBytes, int64_t lessMillis);
    void reset(Period period);
    void read(const Json &json, const std::string &direction); // "_uploaded" or "_downloaded"
};
/** The six arrays, in the order of the 5.0 files. */
void writeCounts(Json &json, const TransferCounts &up, const TransferCounts &down);

struct User {
    static constexpr const char *KEYS = "org.drftpd.master.commands.usermanagement.UserManagement";

    std::string name, group;
    std::vector<std::string> groups;
    std::vector<HostMask> masks;
    PasswordFormat format = PasswordFormat::Plain;
    std::string password;
    Metadata data;
    int64_t credits = 0, idleTime = 0, lastReset = 0;
    TransferCounts uploaded, downloaded;
    std::vector<Json::Member> unknown;

    bool isMemberOf(const std::string &groupName) const;
    bool isAdmin() const { return isMemberOf("siteop"); }
    bool isDeleted() const { return isMemberOf("deleted"); }
    bool allows(const std::string &ident, const Address &address) const;

    int64_t number(const std::string &key) const;
    std::string text(const std::string &key) const;
    double ratio() const;
    void setInt(const std::string &key, int64_t value) { data.set(KEYS, key, Json::boxed("int", std::to_string(value))); }
    void setLong(const std::string &key, int64_t value) { data.set(KEYS, key, Json(value)); }
    void setDate(const std::string &key, int64_t value) { data.set(KEYS, key, Json::boxed("date", std::to_string(value))); }
    void setText(const std::string &key, const std::string &value) { data.set(KEYS, key, Json(value)); }
    void setRatio(double ratio);

    // the TLS certificates that the user logs in with: fingerprint (64 hex digits) and the day it was added
    static constexpr size_t MAX_CERTIFICATES = 20;
    using Certificate = std::pair<std::string, std::string>;
    std::vector<Certificate> certificates() const;
    bool hasCertificate(const std::string &fingerprint) const;
    void addCertificate(const std::string &fingerprint);
    void removeCertificate(const std::string &fingerprint);

    static User fromJson(const Json &json);
    Json toJson() const;

private:
    void setCertificates(const std::vector<Certificate> &all);
};

struct Group {
    static constexpr const char *KEYS = "org.drftpd.master.commands.usermanagement.GroupManagement";

    std::string name;
    std::vector<std::string> admins;
    Metadata data;
    std::vector<Json::Member> unknown;

    bool isAdmin(const std::string &user) const;
    int64_t number(const std::string &key) const;
    double real(const std::string &key) const;
    void setInt(const std::string &key, int64_t value) { data.set(KEYS, key, Json::boxed("int", std::to_string(value))); }

    static Group fromJson(const Json &json);
    Json toJson() const;
};

/** All users and groups. What it returns are copies; update() changes the original. */
class Accounts {
public:
    Accounts(const std::string &userdata, PasswordFormat format, int64_t commitDelayMillis);
    ~Accounts();
    Accounts(const Accounts &) = delete;

    std::optional<User> user(const std::string &name) const; // also a deleted one
    std::vector<User> users() const;                         // sorted by name
    /** The first one for which the function returns true; it runs with the accounts locked. */
    std::optional<User> find(const std::function<bool(const User &)> &isIt) const;
    std::optional<Group> group(const std::string &name) const;
    std::vector<Group> groups() const;

    /** Both throw AccountError for a name that is taken or not allowed. */
    void createUser(const std::string &name, const std::string &group, const std::string &password);
    void createGroup(const std::string &name);
    void removeUser(const std::string &name); // for good
    void removeGroup(const std::string &name);
    void renameUser(const std::string &from, const std::string &to);
    /** The names of the members. */
    std::vector<std::string> renameGroup(const std::string &from, const std::string &to);

    /** False when there is no such user. */
    bool update(const std::string &name, const std::function<void(User &)> &change);
    bool updateGroup(const std::string &name, const std::function<void(Group &)> &change);
    void setDeleted(const std::string &name, bool deleted);

    void setPasswordFormat(PasswordFormat format) { _format = format; }
    void setPassword(const std::string &name, const std::string &password); // throws std::invalid_argument
    /** Also brings a good password to the format that is configured now. */
    bool checkPassword(const std::string &name, const std::string &password);

    bool isGroupAdmin(const User &user) const;
    /** Whether the user administers a group of the other one. */
    bool isGroupAdminOf(const User &admin, const User &other) const;

    /** Whether a connection from the address could be one of a user, and whether that takes an ident lookup. */
    bool knowsAddress(const Address &address, bool &needsIdent) const;
    /** With the reply of that lookup. */
    bool knowsAddress(const Address &address, const std::string &ident) const;

    /** What is over when an hour begins, the longest first: a month, a week, a day or nothing. */
    static std::vector<TransferCounts::Period> endedPeriods(const tm &local, bool weekStartsOnMonday);
    /** Called at the start of each hour; begins new days, weeks, months and years. */
    void newHour(const tm &local, bool weekStartsOnMonday);
    /** Writes all changes to the disk. */
    void flush();

private:
    template<typename T> struct Stored {
        T value;
        bool dirty = false;
    };
    static void checkNewName(const std::string &kind, const std::string &name);
    void checkUserName(const std::string &name, const std::string &except) const;
    void addGroup(const std::string &name);
    void checkGroupName(const std::string &name, const std::string &except) const;
    std::vector<HostMask> allMasks() const;

    const std::string _users, _groups;
    const int64_t _delay;
    std::atomic<PasswordFormat> _format;
    mutable std::mutex _mutex;
    std::mutex _saveMutex; // one at a time writes; taken before _mutex
    std::map<std::string, Stored<User>> _userMap;
    std::map<std::string, Stored<Group>> _groupMap;
    std::condition_variable _wake;
    bool _dirty = false, _stopping = false;
    std::thread _saver;
};

} // namespace drftpd
