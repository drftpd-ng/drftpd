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
#include "speedtests.h"

#include "json.h"
#include "lookup.h"
#include "pattern.h"
#include "plaintext.h"
#include "util.h"

#include <algorithm>
#include <bit>
#include <cmath>
#include <future>

namespace drftpd {

namespace {

constexpr int SHOWN = 5; // servers in a list, and to choose from in a test

std::optional<double> decimalIn(const std::string &text) {
    static const Pattern DECIMAL("-?\\d{1,15}(?:\\.\\d{0,30})?");
    return DECIMAL.matches(text) ? std::optional(std::stod(text)) : std::nullopt;
}

int idIn(const std::string &text) {
    return !text.empty() && text.size() < 10 && text.find_first_not_of("0123456789") == std::string::npos ? std::stoi(text) : 0;
}

std::string twoDigits(double number) {
    char text[64];
    snprintf(text, sizeof text, "%.2f", number);
    return text;
}

std::string plain(double number) { // 48.8566
    char text[64];
    snprintf(text, sizeof text, "%.10g", number);
    return text;
}

float floatIn(const java::ValuePtr &value, const char *name) {
    auto number = value->numbers.find(name);
    return number == value->numbers.end() ? 0 : std::bit_cast<float>(uint32_t(number->second));
}

} // namespace

// ---- uploads ----

void SpeedTestUploads::load(Host &) {
    reload();
    _master.commands.after("STOR", 900, [this](Call &call, Reply &reply) {
        if (!call.transfer || !isFor(call.transfer->path)) {
            return;
        }
        if (reply.code == 226) {
            const FinishedTransfer &transfer = *call.transfer;
            int64_t speed = transfer.millis > 0 ? transfer.bytes * 1000 / transfer.millis : 0;
            User user = call.account();
            _master.announce("speedtest", "", Values{{"path", transfer.path}, {"transferfile", nameOf(transfer.path)},
                    {"user", user.name}, {"group", user.group}, {"slave", transfer.slave},
                    {"size", formatBytes(transfer.bytes)}, {"time", formatDuration(transfer.millis)},
                    {"speed", formatBytes(speed) + "/s"}});
        }
        if (std::optional<Entry> file = _master.vfs.find(call.transfer->path); file && file->isFile()) {
            try {
                _master.files.remove(*file);
            } catch (const VfsError &) { // it is gone already
            }
        }
    });
}

void SpeedTestUploads::reload() {
    std::vector<std::string> directories;
    for (const std::string &path : Properties::loadConfig("plugins/speedtest.conf").list("path")) {
        if (std::string directory = resolvePath("/", trim(path)); !trim(path).empty()) {
            directories.push_back(directory);
        }
    }
    std::lock_guard lock(_mutex);
    _directories = std::move(directories);
}

bool SpeedTestUploads::isFor(const std::string &path) const {
    std::lock_guard lock(_mutex);
    return std::any_of(_directories.begin(), _directories.end(), [&](const std::string &directory) {
        return path.starts_with(directory == "/" ? directory : directory + "/");
    });
}

// ---- servers ----

double Location::kilometersTo(const Location &other) const {
    auto radians = [](double degrees) { return degrees * M_PI / 180; };
    double a = radians(latitude), b = radians(other.latitude);
    double cosine = std::sin(a) * std::sin(b) + std::cos(a) * std::cos(b) * std::cos(radians(longitude - other.longitude));
    return std::acos(std::clamp(cosine, -1.0, 1.0)) * 180 / M_PI * 60 * 1.1515 * 1.609344;
}

std::vector<TestServer> serversInXml(const std::string &xml) {
    std::vector<TestServer> servers;
    for (size_t pos = 0; (pos = xml.find("<server", pos)) != std::string::npos;) {
        pos += 7;
        size_t end = xml.find('>', pos);
        if (end == std::string::npos || !isspace(uint8_t(xml[pos]))) { // <servers>
            continue;
        }
        std::map<std::string, std::string> values;
        const std::string tag = xml.substr(pos, end - pos);
        for (size_t start = 0; start < tag.size();) {
            size_t first = tag.find_first_not_of(" \t\r\n/", start);
            size_t equals = first == std::string::npos ? first : tag.find('=', first);
            size_t open = equals == std::string::npos ? equals : tag.find_first_of("\"'", equals);
            size_t close = open == std::string::npos ? open : tag.find(tag[open], open + 1);
            if (close == std::string::npos) {
                break;
            }
            values[trim(tag.substr(first, equals - first))] = withoutEntities(tag.substr(open + 1, close - open - 1));
            start = close + 1;
        }
        auto latitude = decimalIn(values["lat"]), longitude = decimalIn(values["lon"]);
        if (!values["url"].empty() && latitude && longitude) {
            servers.push_back({values["url"], values["host"], values["name"], values["country"], values["cc"],
                               values["sponsor"], idIn(values["id"]), {*latitude, *longitude}});
        }
        pos = end;
    }
    return servers;
}

std::vector<TestServer> serversInJson(const std::string &json) {
    std::vector<TestServer> servers;
    try {
        const Json list = Json::parse(json);
        if (list.kind() != Json::Array) {
            return servers;
        }
        for (const Json &one : list.items()) {
            if (one.kind() != Json::Object) {
                continue;
            }
            auto text = [&](const char *name) {
                const Json &value = one.at(name);
                return value.kind() == Json::String || value.kind() == Json::Number ? value.text() : "";
            };
            auto latitude = decimalIn(text("lat")), longitude = decimalIn(text("lon"));
            if (!text("url").empty() && (latitude || text("lat").empty()) && (longitude || text("lon").empty())) {
                servers.push_back({text("url"), text("host"), text("name"), text("country"), text("cc"), text("sponsor"),
                                   idIn(text("id")), {latitude.value_or(0), longitude.value_or(0)},
                                   decimalIn(text("distance"))});
            }
        }
    } catch (const JsonError &) {
        servers.clear();
    }
    return servers;
}

std::vector<TestServer> SpeedTestNet::download(const std::vector<std::string> &urls) {
    std::map<std::string, TestServer> all; // the lists have the same servers
    for (const std::string &url : urls) {
        try {
            for (TestServer &server : serversInXml(fetch(url))) {
                all.try_emplace(server.url, server);
            }
        } catch (const std::runtime_error &e) {
            logWarn("No servers for speed tests from " + url + ": " + e.what());
        }
    }
    std::vector<TestServer> servers;
    for (auto &[url, server] : all) {
        servers.push_back(std::move(server));
    }
    return servers;
}

SpeedTestNet::Servers SpeedTestNet::allServers() {
    {
        std::lock_guard lock(_mutex);
        if (_servers) {
            return _servers;
        }
    }
    auto servers = std::make_shared<const std::vector<TestServer>>(download(settings().urls));
    std::lock_guard lock(_mutex);
    return _servers = servers;
}

std::vector<TestServer> SpeedTestNet::nearestOf(const SlavePtr &slave, int limit) const {
    try {
        java::ValuePtr answer = slave->request("speedTestServers", {std::to_string(limit)});
        java::ValuePtr json = answer && answer->fields.count("_json") ? answer->fields.at("_json") : nullptr;
        return json ? serversInJson(json->text) : std::vector<TestServer>();
    } catch (const std::runtime_error &e) {
        logWarn("Slave " + slave->name() + " has no list of servers for speed tests: " + e.what());
        return {};
    }
}

// ---- where a slave is ----

Location SpeedTestNet::lookUp(const SlavePtr &slave) {
    std::optional<Address> address = slave->passiveAddress(0);
    for (const char *local : {"127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "::1/128", "fc00::/7", "fe80::/10"}) {
        if (!address || address->inNetwork(local)) {
            return {};
        }
    }
    try {
        const Json json = Json::parse(fetch("https://ipinfo.io/" + address->longText() + "/json"));
        std::vector<std::string> parts = split(json.string("loc"), ',');
        auto latitude = decimalIn(parts.at(0)), longitude = decimalIn(parts.size() == 2 ? parts[1] : "");
        if (latitude && longitude) {
            return {*latitude, *longitude};
        }
        logWarn("ipinfo.io does not know where slave " + slave->name() + " is");
    } catch (const std::exception &e) {
        logWarn("The location of slave " + slave->name() + " can not be looked up: " + e.what());
    }
    return {};
}

Location SpeedTestNet::locate(const SlavePtr &slave, bool isUpdate, bool hasAsked) {
    Location own{decimalIn(slave->property("lat")).value_or(0), decimalIn(slave->property("lon")).value_or(0)};
    if (own.isKnown() && !isUpdate) {
        return own;
    }
    if (Location found = lookUp(slave); found.isKnown()) {
        slave->setProperty("lat", plain(found.latitude));
        slave->setProperty("lon", plain(found.longitude));
        return found;
    }
    if (own.isKnown()) {
        return own;
    }
    Location derived;
    {
        std::lock_guard lock(_mutex);
        derived = _derived[slave->name()];
    }
    if (hasAsked || (derived.isKnown() && !isUpdate)) {
        return derived;
    }
    std::vector<TestServer> nearest = nearestOf(slave, 1);
    if (!nearest.empty() && nearest[0].location.isKnown()) {
        derived = nearest[0].location;
        logInfo("Slave " + slave->name() + " is near the test server " + nearest[0].name + " in " + nearest[0].country);
        std::lock_guard lock(_mutex);
        _derived[slave->name()] = derived;
    }
    return derived;
}

// ---- commands ----

void SpeedTestNet::load(Host &) {
    reload();
    _master.commands.add("SpeedTest.doSITE_SPEEDTEST", [this](Call &call) { return test(call); });
    _master.commands.add("SpeedTest.doSITE_REFRESHSPEEDTEST", [this](Call &call) { return refresh(call); });
}

void SpeedTestNet::reload() {
    Properties config = Properties::loadConfig("plugins/speedtest.net.conf");
    Settings settings;
    std::string unit = config.get("distance.unit", "K");
    settings.unit = unit.starts_with("M") || unit.starts_with("N") ? unit[0] : 'K';
    settings.asksSlaves = equalsIgnoreCase(trim(config.get("server.selection", "geo")), "slave");
    settings.urls = {"http://www.speedtest.net/speedtest-servers-static.php",
            "http://c.speedtest.net/speedtest-servers-static.php", "http://www.speedtest.net/speedtest-servers.php",
            "http://c.speedtest.net/speedtest-servers.php"};
    if (std::string url = trim(config.get("url.servers", "")); !url.empty()) {
        settings.urls = {url};
    }
    std::lock_guard lock(_mutex);
    _settings = settings;
}

SpeedTestNet::Settings SpeedTestNet::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

/** The text of the theme that fits where the command came from. */
static std::string format(Call &call, const std::string &key, const Values &values) {
    return call.session.format("speedtest." + key, values);
}

/** SITE REFRESHSPEEDTEST */
Reply SpeedTestNet::refresh(Call &call) {
    auto servers = std::make_shared<const std::vector<TestServer>>(download(settings().urls));
    {
        std::lock_guard lock(_mutex);
        _servers = servers;
    }
    return {200, format(call, "servers.refresh", {})};
}

Values SpeedTestNet::valuesOf(const SlavePtr &slave, const Location &location, const TestServer &server) const {
    const char unit = settings().unit;
    double distance = server.kilometers.value_or(server.location.kilometersTo(location))
            / (unit == 'M' ? 1.609344 : unit == 'N' ? 1.852 : 1);
    return {{"slave.name", slave->name()}, {"slave.lat", plain(location.latitude)}, {"slave.lon", plain(location.longitude)},
            {"server.url", server.url}, {"server.name", server.name}, {"server.country", server.country},
            {"server.cc", server.countryCode}, {"server.sponsor", server.sponsor}, {"server.id", std::to_string(server.id)},
            {"server.host", server.host}, {"server.latency", "0"}, {"server.latitude", plain(server.location.latitude)},
            {"server.longitude", plain(server.location.longitude)}, {"distance", distance < 1 ? "<1.00" : twoDigits(distance)},
            {"unit", unit == 'M' ? "mi" : unit == 'N' ? "nmi" : "km"}};
}

std::optional<SpeedTestNet::Test> SpeedTestNet::prepare(Call &call, const SlavePtr &slave, const std::string &option) {
    Values values{{"slave.name", slave->name()}};
    auto refuse = [&](const std::string &key) {
        printText(call, format(call, key, values), 500);
        return std::nullopt;
    };
    if (!slave->isOnline()) {
        return refuse("slave.offline");
    }
    const int wantedId = idIn(option);
    bool asksSlave = settings().asksSlaves;
    if (std::string own = trim(slave->property("speedtest.selection")); !own.empty()) {
        if (equalsIgnoreCase(own, "slave") || equalsIgnoreCase(own, "geo")) {
            asksSlave = equalsIgnoreCase(own, "slave");
        } else {
            values["selection.value"] = own;
            printText(call, format(call, "selection.unknown", values));
        }
    }
    asksSlave = asksSlave && wantedId == 0;

    Test test{slave, {}, asksSlave ? nearestOf(slave, SHOWN) : std::vector<TestServer>()};
    if (!test.servers.empty()) {
        test.location = {decimalIn(slave->property("lat")).value_or(0), decimalIn(slave->property("lon")).value_or(0)};
    } else {
        Servers all = allServers();
        if (all->empty()) {
            return refuse("servers.empty");
        }
        test.location = locate(slave, option == "-update", asksSlave);
        if (!test.location.isKnown()) {
            return refuse("slave.geoip.error");
        }
        std::vector<std::pair<double, const TestServer *>> sorted;
        for (const TestServer &server : *all) {
            if (wantedId == 0 || server.id == wantedId) {
                sorted.emplace_back(server.location.kilometersTo(test.location), &server);
            }
        }
        std::sort(sorted.begin(), sorted.end(), [](const auto &a, const auto &b) {
            return std::pair(a.first, a.second->id) < std::pair(b.first, b.second->id);
        });
        for (const auto &[distance, server] : sorted) {
            test.servers.push_back(*server);
        }
    }
    test.servers.resize(std::min<size_t>(test.servers.size(), wantedId != 0 ? 1 : SHOWN));
    if (test.servers.empty()) {
        values["server.id"] = option;
        return refuse("server.id.error");
    }
    return test;
}

Reply SpeedTestNet::run(Call &call, const Test &test) const {
    std::vector<std::string> urls;
    for (const TestServer &server : test.servers) {
        urls.push_back(server.url);
    }
    try {
        java::ValuePtr answer = test.slave->request("speedTest", {join(urls, " ")});
        java::ValuePtr result = answer && answer->fields.count("_speedtest") ? answer->fields.at("_speedtest") : nullptr;
        java::ValuePtr url = result && result->fields.count("url") ? result->fields.at("url") : nullptr;
        auto server = std::find_if(test.servers.begin(), test.servers.end(),
                                   [&](const TestServer &server) { return url && server.url == url->text; });
        if (server == test.servers.end()) {
            return {500, test.slave->name() + ": none of the test servers answered"};
        }
        Values values = valuesOf(test.slave, test.location, *server);
        values["server.latency"] = std::to_string(result->numbers["latency"]);
        values["speed.up"] = twoDigits(floatIn(result, "up"));
        values["speed.down"] = twoDigits(floatIn(result, "down"));
        return {200, format(call, "slave.result", values)};
    } catch (const std::runtime_error &e) {
        return {500, test.slave->name() + ": " + e.what()};
    }
}

/** SITE SPEEDTEST <slave> [-list|-update|<id of a server>] */
Reply SpeedTestNet::test(Call &call) {
    std::vector<std::string> words = call.words();
    const std::string option = words.size() > 1 ? words[1] : "";
    if (words.empty() || !(option.empty() || option == "-list" || option == "-update" || idIn(option) > 0)) {
        throw ImproperUsage();
    }
    std::vector<SlavePtr> slaves;
    if (size_t star = words[0].find('*'); star != std::string::npos) {
        for (const SlavePtr &slave : _master.slaves.all()) {
            if (slave->name().starts_with(words[0].substr(0, star))) {
                slaves.push_back(slave);
            }
        }
    } else if (SlavePtr slave = _master.slaves.find(words[0])) {
        slaves.push_back(slave);
    }
    if (slaves.empty()) {
        return {500, format(call, "slavename.error", {{"slave.name", words[0]}})};
    }
    std::vector<std::future<Reply>> running;
    for (const SlavePtr &slave : slaves) {
        std::optional<Test> test = prepare(call, slave, option);
        if (!test) {
            continue;
        }
        if (option == "-list") {
            for (const TestServer &server : test->servers) {
                printText(call, format(call, "slave.server.list", valuesOf(slave, test->location, server)));
            }
            continue;
        }
        printText(call, format(call, "start.test", {{"slave.name", slave->name()}}));
        running.push_back(std::async(std::launch::async, [this, &call, test = *test] { return run(call, test); }));
    }
    for (std::future<Reply> &result : running) {
        Reply reply = result.get();
        printText(call, reply.text, reply.code);
    }
    return replies::ok();
}

} // namespace drftpd
