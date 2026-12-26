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

#include <memory>
#include <string>
#include <vector>

/** The plugins that config/plugins.conf names, from the directory "plugins" of the master. */
namespace drftpd {

class Master;
struct Entry;

class Plugins {
public:
    explicit Plugins(Master &master);
    ~Plugins();

    /** Throws std::runtime_error when one can not be loaded. */
    void load(const std::vector<std::string> &names);
    void add(std::unique_ptr<plugin::Plugin> plugin, const std::string &name); // that is part of the program
    std::vector<std::string> reload(); // the errors
    void unload();
    std::vector<std::string> names() const; // with the versions

    void publish(const plugin::Event &event) const;
    /** What the plugins add to a listing. */
    std::vector<Entry> listingEntries(const std::string &path, const std::vector<Entry> &content) const;

private:
    class HostOf;
    struct Loaded;
    void start(std::unique_ptr<Loaded> loaded);

    Master &_master;
    std::vector<std::unique_ptr<Loaded>> _loaded;
};

} // namespace drftpd
