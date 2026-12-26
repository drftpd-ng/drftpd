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

#include "permissions.h"

/** The rules for passwords and masks, the dates on which accounts end, and the notes of the admins. */
namespace drftpd {

/** One reading of securepass.conf, ipsecurity.conf and expireduser.conf. */
class AccountRules {
public:
    static std::shared_ptr<const AccountRules> load();
    static std::shared_ptr<const AccountRules> parse(const std::string &securepass, const std::string &ipsecurity);

    /** For a user that is not there yet: null. Then only the rules for all users count. */
    bool allowsPassword(const std::string &password, const User *user, const Accounts &accounts) const;
    std::string passwordRules(const User *user, const Accounts &accounts) const;

    /** With how many masks there are already. */
    bool allowsMask(const HostMask &mask, size_t existing, const User *user, const Accounts &accounts) const;
    std::string maskRules(const User *user, const Accounts &accounts) const;
    /** What is wrong with a network range; empty for a good one, and for other masks. */
    static std::string rangeError(const std::string &host);

    static bool isExpired(const User &user);
    static std::optional<int64_t> expires(const User &user);
    static std::vector<std::string> notes(const User &user);
    /** At the start of a day: what expireduser.conf wants for expired users. */
    void treatExpired(Accounts &accounts) const;

private:
    struct PasswordRule {
        int length, lower, upper, digits, special;
        Permission permission;
    };
    struct MaskRule {
        bool needsIdent, isHostName, isV6;
        std::vector<std::string> octets; // of IPv4 or a host name: "X", or "*" where the mask may have a "*"
        int groups;                      // of IPv6: how many must be given
        size_t maxMasks;                 // 0: any number
        Permission permission;
        bool allows(const std::string &host) const;
    };
    static bool applies(const Permission &permission, const User *user, const Accounts &accounts);

    std::vector<PasswordRule> _passwords;
    std::vector<MaskRule> _masks;
    bool _deletesExpired = false, _purgesExpired = false;
    std::vector<std::string> _toggledGroups;
    std::string _expiredGroup;
};

} // namespace drftpd
