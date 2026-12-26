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
#include "pattern.h"

namespace drftpd {

/** Deletes the oldest releases when they are old enough, or when a slave is full. config/plugins/autofreespace.conf */
class AutoFreeSpace : public plugin::Plugin {
public:
    explicit AutoFreeSpace(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    enum class Mode { Disabled, Date, Space };
    struct Place { // where releases may be deleted: a section or a path
        std::string section, path;
        int64_t wipeAfter; // milliseconds
    };
    struct Settings {
        Mode mode;
        bool onlyAnnounces, allSections;
        int64_t keepFree, cycle; // bytes, milliseconds
        int maxIterations;
        std::vector<Pattern> excludedNames;
        std::vector<std::string> excludedSlaves;
        std::vector<Place> places;
    };
    std::shared_ptr<const Settings> settings() const;
    static std::optional<Place> placeFrom(const Properties &config, const std::string &number, Mode mode);

    void clean();
    void cleanByDate(const Settings &settings, const Slave &slave, std::set<std::string> &announced) const;
    void cleanBySpace(const Settings &settings, const Slave &slave, std::set<std::string> &announced) const;
    /** The directories with the releases. */
    std::vector<std::string> directories(const Place &place) const;
    std::optional<Entry> oldestIn(const Settings &settings, const std::string &directory,
                                  const std::string &slave) const;
    std::optional<Entry> oldest(const Settings &settings, const std::string &slave,
                                const std::set<std::string> &announced) const;
    /** For IRC: a release that goes, or that the slave is full. */
    void announce(const Slave &slave, const std::optional<Entry> &release) const;
    int64_t sizeOn(const Entry &release, const std::string &slave) const;

    Master &_master;
    mutable std::mutex _mutex;
    std::shared_ptr<const Settings> _settings;
    int64_t _next = 0;
};

} // namespace drftpd
