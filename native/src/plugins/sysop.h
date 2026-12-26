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

#include "drftpd/plugin.h"
#include "master.h"

namespace drftpd {

/** Tells the siteops on IRC who logs in and which commands change accounts. config/plugins/sysop.conf */
class Sysop : public plugin::Plugin {
public:
    explicit Sysop(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

    /** The command as others may see it: without passwords. Empty when it had too few arguments. */
    static std::string shown(const std::string &command, const std::string &argument);

private:
    enum class Shown { All, Nothing, Successful, Failed };

    void afterLogin(Call &call, const std::string &command, const Reply &reply);
    void afterCommand(Call &call, const Reply &reply);
    /** The first command of a session that is logged in and has told what its program is. */
    void tellClient(Call &call);
    bool isShown(const std::string &command, bool isSuccess) const;
    void announce(const std::string &key, const std::string &user, const std::string &message, const Reply &reply) const;

    Master &_master;
    mutable std::mutex _mutex;
    std::map<std::string, Shown> _shown; // by the key in the configuration
};

} // namespace drftpd
