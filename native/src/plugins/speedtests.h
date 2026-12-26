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

/** Deletes what is uploaded to the directories for speed tests. config/plugins/speedtest.conf */
class SpeedTestUploads : public plugin::Plugin {
public:
    explicit SpeedTestUploads(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    bool isFor(const std::string &path) const;

    Master &_master;
    mutable std::mutex _mutex;
    std::vector<std::string> _directories;
};

/** Where something is, in degrees; 0, 0 when that is not known. */
struct Location {
    double latitude = 0, longitude = 0;

    bool isKnown() const { return latitude != 0 || longitude != 0; }
    double kilometersTo(const Location &other) const;
};

/** A server of speedtest.net. */
struct TestServer {
    std::string url, host, name, country, countryCode, sponsor;
    int id = 0;
    Location location;
    std::optional<double> kilometers = {}; // as speedtest.net told a slave
};
std::vector<TestServer> serversInXml(const std::string &xml);
/** The answer of a slave. Entries that make no sense are left out. */
std::vector<TestServer> serversInJson(const std::string &json);

/** SITE SPEEDTEST: slaves measure their connection with the servers of speedtest.net. config/plugins/speedtest.net.conf */
class SpeedTestNet : public plugin::Plugin {
public:
    explicit SpeedTestNet(Master &master) : _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct Settings {
        char unit = 'K';
        bool asksSlaves = false;
        std::vector<std::string> urls;
    };
    using Servers = std::shared_ptr<const std::vector<TestServer>>;
    /** What one slave is going to do. */
    struct Test {
        SlavePtr slave;
        Location location;
        std::vector<TestServer> servers;
    };

    Reply test(Call &call);
    Reply refresh();
    /** Prints why, when the slave can not do the test. */
    std::optional<Test> prepare(Call &call, const SlavePtr &slave, const std::string &option);
    /** What to print about it. */
    Reply run(const Test &test) const;

    /** Downloads the list the first time. */
    Servers allServers();
    static std::vector<TestServer> download(const std::vector<std::string> &urls);
    std::vector<TestServer> nearestOf(const SlavePtr &slave, int limit) const;
    Location locate(const SlavePtr &slave, bool isUpdate, bool hasAsked);
    static Location lookUp(const SlavePtr &slave);

    Values valuesOf(const SlavePtr &slave, const Location &location, const TestServer &server) const;
    std::string format(const std::string &key, const Values &values) const;
    Settings settings() const;

    Master &_master;
    mutable std::mutex _mutex;
    Settings _settings;
    Servers _servers; // null until they are needed
    std::map<std::string, Location> _derived; // from the nearest server, by the name of the slave
};

} // namespace drftpd
