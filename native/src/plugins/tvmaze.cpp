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
#include "tvmaze.h"

#include "http.h"

#include <algorithm>

namespace drftpd {

namespace {
constexpr const char *SHOW_CLASS = "org.drftpd.tvmaze.master.metadata.TvMazeInfo";
constexpr const char *SHOW_KEY = "tvmaze";
}

TvMaze::Settings::Settings(const Properties &config)
        : LookupSettings(config, "tvmazebar", 0, 5), apiUrl(trim(config.get("url.api", "https://api.tvmaze.com"))),
          dates(config.get("date.show", "yyyy-MM-dd"), config.get("time.show", "EEEE, HH:mm"), config.get("timezone", "")) {
}

std::vector<std::string> TvMaze::Settings::allSections() const {
    std::vector<std::string> sections = raceSections;
    sections.insert(sections.end(), hdSections.begin(), hdSections.end());
    sections.insert(sections.end(), sdSections.begin(), sdSections.end());
    return sections;
}

TvMaze::TvMaze(Master &master, Find *find)
        : _master(master),
          _queue([this](const std::string &directory) {
              lookUp(directory);
              announce(directory);
          }, [this] { return settings()->delay(); }) {
    if (find) {
        addOptions(*find);
    }
}

void TvMaze::load(Host &host) {
    reload();
    host.listen([this](const plugin::Event &event) {
        if (event.type == plugin::Event::DirectoryCreated) {
            check(event.path);
        }
    });
    Commands &commands = _master.commands;
    commands.after("SITE PRE", 100, [this](Call &call, Reply &) {
        if (!call.released.empty()) {
            check(call.released);
        }
    });
    commands.add("TvMaze.doSITE_TV", [this](Call &call) { return show(call); });
    commands.add("TvMaze.doSITE_CREATETV", [this](Call &call) { return create(call); });
    commands.add("TvMaze.doSITE_REMOVETV", [this](Call &call) { return remove(call); });
    commands.add("TvMaze.doSITE_TVQUEUE", [this](Call &call) {
        return Reply(200, call.session.format("tv.queue", {{"size", std::to_string(_queue.size())}}));
    });
    host.addToListings([this](const std::string &path, const std::vector<plugin::File> &) {
        std::vector<plugin::File> bars;
        auto settings = this->settings();
        if (std::optional<Show> show = settings->hasBar ? known(path) : std::nullopt) {
            std::string name = _master.theme()->format("tvmaze.dir", settings->dates.valuesOf(*show));
            bars.push_back(barIn(_master, path, name, settings->barIsDirectory));
        }
        return bars;
    });
    _queue.start();
}

void TvMaze::reload() {
    auto settings = std::make_shared<const Settings>(Properties::loadConfig("plugins/tvmaze.conf"));
    std::lock_guard lock(_mutex);
    _settings = settings;
}

TvMaze::SettingsPtr TvMaze::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

std::optional<Show> TvMaze::known(const std::string &directory) const {
    try {
        std::optional<Json> json = _master.vfs.metadata(directory, SHOW_CLASS, SHOW_KEY);
        return json ? std::optional(keptShow(*json)) : std::nullopt;
    } catch (const VfsError &) { // it is gone
        return std::nullopt;
    }
}

// ---- looking it up ----

void TvMaze::check(const std::string &directory) {
    auto settings = this->settings();
    std::string name = nameOf(directory);
    if (isReleaseName(name) && !settings->isExcluded(name) && isInSection(_master, directory, settings->raceSections)) {
        known(directory) ? announce(directory) : _queue.add(directory);
    }
}

void TvMaze::announce(const std::string &directory) const {
    if (std::optional<Show> show = known(directory)) {
        Values values = settings()->dates.valuesOf(*show);
        values["release"] = nameOf(directory);
        _master.announce("tvmaze", directory, [values](Announcer &to) { to.say("tvmaze.announce", values); });
    }
}

void TvMaze::lookUp(const std::string &directory) {
    std::optional<Entry> entry = _master.vfs.find(directory);
    if (entry && entry->isDirectory() && !known(directory)) {
        Show show = search(*settings(), entry->name);
        try {
            _master.vfs.setMetadata(directory, SHOW_CLASS, SHOW_KEY, toJson(show));
        } catch (const VfsError &e) { // it was deleted or moved in the meantime
            logDebug("The show of " + directory + " can not be kept: " + e.what());
        }
    }
}

Show TvMaze::search(const Settings &settings, const std::string &text) {
    ShowQuery query = ShowQuery::parse(text);
    std::string title = settings.withoutFiltered(query.title);
    for (const char *separator : {".", "-", "_"}) {
        title = replaced(title, separator, " ");
    }
    std::vector<std::string> words = split(title, ' ');
    std::erase(words, "");
    auto get = [](const std::string &url) {
        try {
            return Json::parse(fetch(url));
        } catch (const JsonError &) {
            throw std::runtime_error("the answer is not the expected JSON");
        }
    };
    const std::string shows = settings.apiUrl + "/search/shows?q=" + replaced(formEncode(join(words, " ")), "+", "%20");
    std::string id = bestShow(get(shows), query);
    if (id.empty()) {
        throw std::runtime_error("No show matched search criteria [show=" + text + ",year=" + query.year + ",country="
                                 + query.country + "]");
    }
    Json json = get(settings.apiUrl + "/shows/" + formEncode(id) + (query.season >= 0 ? "?embed=episodes" : ""));
    Show show = showFrom(json, query);
    for (auto [name, episode] : {std::pair("previousepisode", &show.previous), {"nextepisode", &show.next}}) {
        if (std::string link = episodeLink(json, name); !link.empty()) {
            *episode = episodeFrom(get(link));
        }
    }
    return show;
}

// ---- commands ----

/** SITE TV [-v] <show> [season and episode] */
Reply TvMaze::show(Call &call) {
    if (call.argument.empty()) {
        throw ImproperUsage();
    }
    auto settings = this->settings();
    std::string text = trim(call.argument);
    bool isVerbose = lowerCase(text).starts_with("-v");
    text = trim(isVerbose ? text.substr(2) : text);
    const std::string suffix = isVerbose ? ".verbose" : "";
    Reply reply = replies::ok();
    Show show;
    try {
        show = search(*settings, text);
    } catch (const std::runtime_error &e) {
        addText(reply, call.session.format("tv.none", {{"searchstr", text}, {"error", e.what()}}));
        return reply;
    }
    if (show.episodes.empty()) {
        Values values = settings->dates.valuesOf(show);
        values["prevep"] = show.previous ? call.session.format("tv.prevep" + suffix, values) : "";
        values["nextep"] = show.next ? call.session.format("tv.nextep" + suffix, values) : "";
        addText(reply, trim(call.session.format("tv.show" + suffix, values)));
    } else if (show.episodes.size() == 1) {
        Values values = settings->dates.valuesOf(show);
        values["release"] = settings->searchesReleases ? releasesOf(call, *settings, show, "tv.ep.release" + suffix) : "";
        addText(reply, trim(call.session.format("tv.ep" + suffix, values)));
    } else {
        addText(reply, call.session.format("tv.ep.season.header" + suffix, settings->dates.valuesOf(show)));
        for (const Episode &episode : show.episodes) {
            addText(reply, call.session.format("tv.ep.season" + suffix, settings->dates.valuesOf(show, episode)));
        }
    }
    return reply;
}

std::string TvMaze::releasesOf(Call &call, const Settings &settings, const Show &show, const std::string &key) const {
    User user = call.account();
    const Episode &wanted = show.episodes[0];
    auto count = [&](const std::vector<std::string> &sections) {
        size_t found = 0;
        for (const std::string &name : sections) {
            std::optional<Section> section = _master.sections()->named(trim(name), _master.vfs);
            if (!section || section->path == "/" || !_master.vfs.find(section->path)) {
                continue;
            }
            _master.files.walk(_master.vfs.get(section->path), [&](const Entry &entry) {
                std::optional<Show> other = entry.isDirectory() ? known(entry.path) : std::nullopt;
                found += other && other->id == show.id && other->episodes.size() == 1
                        && other->episodes[0].season == wanted.season && other->episodes[0].number == wanted.number
                        && !_master.files.isHidden(user, entry.path, true);
            });
        }
        return found;
    };
    size_t hd = count(settings.hdSections), sd = count(settings.sdSections);
    return call.session.format(key, {{"foundHD", hd ? "Yes" : "No"}, {"foundSD", sd ? "Yes" : "No"},
                                     {"results", std::to_string(hd + sd)}});
}

std::vector<std::string> TvMaze::directoriesOf(Call &call, const std::string &start) const {
    std::vector<std::string> starts, found;
    std::vector<std::string> sections = settings()->allSections();
    if (start != "/") {
        if (isInSection(_master, start, sections)) {
            starts.push_back(start);
        }
    } else {
        for (const std::string &name : sections) {
            std::optional<Section> section = _master.sections()->named(trim(name), _master.vfs);
            if (section && section->path != "/" && _master.vfs.find(section->path)
                    && std::find(starts.begin(), starts.end(), section->path) == starts.end()) {
                starts.push_back(section->path);
            }
        }
    }
    User user = call.account();
    for (const std::string &path : starts) {
        _master.files.walk(_master.vfs.get(path), [&](const Entry &entry) {
            if (entry.isDirectory() && !_master.files.isHidden(user, entry.path, true)) {
                found.push_back(entry.path);
            }
        });
    }
    return found;
}

/** SITE CREATETV [path] */
Reply TvMaze::create(Call &call) {
    std::string start;
    try {
        start = directoryOf(call);
    } catch (const VfsError &) {
        return {500, "Failed getting path, invalid or no permission!"};
    }
    std::vector<std::string> directories = directoriesOf(call, start);
    if (directories.empty()) {
        return {500, "Unable to find any directories within your current working directory that is configured for TV "
                     "processing. Aborting"};
    }
    auto format = [&](const std::string &key, const std::string &path) {
        return call.session.format("createtvmaze." + key, {{"dirname", nameOf(path)}, {"dirpath", path}});
    };
    printText(call, format("start", start));
    for (const std::string &directory : directories) {
        if (call.session.isAborted()) {
            return {200, format("aborted", start)};
        }
        if (!isReleaseName(nameOf(directory))) {
            continue;
        }
        if (known(directory)) {
            printText(call, format("cache", directory));
            continue;
        }
        try {
            lookUp(directory);
        } catch (const std::runtime_error &e) {
            logWarn("No show for " + directory + ": " + e.what());
        }
        if (known(directory)) {
            printText(call, format("add", directory));
        }
        if (!_queue.pause()) {
            return {200, format("aborted", start)};
        }
    }
    return {200, format(call.session.isAborted() ? "aborted" : "complete", start)};
}

/** SITE REMOVETV [path] */
Reply TvMaze::remove(Call &call) {
    std::string start;
    try {
        start = directoryOf(call);
    } catch (const VfsError &) {
        return {500, "Failed getting path, invalid or no permission!"};
    }
    std::vector<std::string> directories = directoriesOf(call, start);
    if (directories.empty()) {
        return {500, "Unable to find any directories within your current working directory that is configured for TV "
                     "processing. Aborting"};
    }
    auto format = [&](const std::string &key, const std::string &path) {
        return call.session.format("removetvmaze." + key, {{"dirname", nameOf(path)}, {"dirpath", path}});
    };
    printText(call, format("start", start));
    for (const std::string &directory : directories) {
        if (!call.session.isAborted() && known(directory)) {
            _master.vfs.setMetadata(directory, SHOW_CLASS, SHOW_KEY, std::nullopt);
            printText(call, format("remove", directory));
        }
    }
    return {200, format(call.session.isAborted() ? "aborted" : "complete", start)};
}

// ---- for SITE FIND ----

std::string TvMaze::describe(const Entry &directory) const {
    const std::string line(41, '#');
    std::optional<Show> show = known(directory.path);
    if (!show) {
        return line + "\nNO TvMaze INFO FOUND FOR: " + directory.path;
    }
    return line + "\n# Title # - " + show->name + "\n# Genre # - " + join(show->genres, ", ") + "\n# URL # - " + show->url
            + "\n# Plot #\n" + wrapped(show->summary, 70);
}

void TvMaze::addOptions(Find &find) {
    using IsMatch = std::function<bool(const Show &)>;
    auto add = [&](const std::string &name, const std::string &help, std::function<IsMatch(const std::string &)> make) {
        find.add("tv" + name, {help, true, [this, make](Find::Query &query, const Find::Words &words) {
            query.type = Entry::Directory;
            query.conditions.push_back([this, isMatch = make(join(words, " "))](const Entry &entry) {
                std::optional<Show> show = known(entry.path);
                return show && isMatch(*show);
            });
        }});
    };
    const std::string releases = "Search for tv releases ";
    auto addText = [&](const std::string &name, const std::string &help, std::string Show::*field) {
        add(name, help, [field](const std::string &text) -> IsMatch {
            return [field, isMatch = Find::wordsIn(text)](const Show &show) { return isMatch(show.*field); };
        });
    };
    addText("name", "<name> # " + releases + "matching provided name", &Show::name);
    addText("type", "<type> # " + releases + "that are the provided type", &Show::type);
    addText("status", "<status> # " + releases + "that match the provided status", &Show::status);
    addText("language", "<name> # " + releases + "that have the provided language name", &Show::language);
    addText("country", "<name> # " + releases + "that originate from the provided country", &Show::country);
    addText("network", "<name> # " + releases + "that originate from the provided network", &Show::network);
    add("genre", "<name> # " + releases + "matching provided genre", [](const std::string &text) -> IsMatch {
        return [isMatch = Find::wordsIn(text)](const Show &show) { return isMatch(join(show.genres, " ")); };
    });
    for (auto &[name, what, field] : std::initializer_list<std::tuple<std::string, std::string, int Episode::*>>{
             {"season", "season", &Episode::season}, {"number", "episode", &Episode::number}}) {
        add(name, "<number> # " + releases + "that have the provided " + what + " number",
            [field = field](const std::string &text) -> IsMatch {
                int64_t number;
                try {
                    number = parseLong(text);
                } catch (const std::invalid_argument &) {
                    throw Find::BadArgument("Invalid number: " + text);
                }
                return [field, number](const Show &show) {
                    return std::any_of(show.episodes.begin(), show.episodes.end(),
                                       [&](const Episode &episode) { return episode.*field == number; });
                };
            });
    }
    find.addText("printtvmaze", [this](const Entry &entry) { return describe(entry); });
}

} // namespace drftpd
