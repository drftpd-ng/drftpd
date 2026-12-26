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

#include "master.h"

#include <memory>
#include <mutex>

namespace drftpd {

/** Refuses uploads and new directories whose name is already on the site. config/plugins/dupecheck.conf */
class DupeCheck : public plugin::Plugin {
public:
    explicit DupeCheck(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Settings {
        bool files = false, directories = false;
        std::optional<Pattern> exempt;
    };

    std::optional<Reply> check(Call &call, bool Settings::*isOn);
    bool isAllowed(const Entry &entry);
    Reply undupe(Call &call);

    Master &_master;
    std::mutex _mutex;
    std::shared_ptr<const Settings> _settings;
};

} // namespace drftpd
