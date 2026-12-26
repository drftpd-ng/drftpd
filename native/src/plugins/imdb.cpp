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
#include "imdb.h"

#include "text.h"

#include <algorithm>

namespace drftpd {

namespace {

constexpr const char *INFO_CLASS = "org.drftpd.imdb.common.IMDBInfo";
constexpr const char *INFO_KEY = "imdb";

bool isNfo(const std::string &name) {
    return hasExtension(name, ".nfo") && !hasExtension(name, "imdb.nfo");
}

std::string decimal(int rating) {
    return std::to_string(rating / 10) + "." + std::to_string(rating % 10);
}

struct BadSetting : std::runtime_error {
    using std::runtime_error::runtime_error;
};

int numberFrom(const Properties &config, const std::string &key, int fallback, int least, int most) {
    std::string text = trim(config.get(key, ""));
    try {
        int64_t number = text.empty() ? fallback : parseLong(text);
        if (number >= least && number <= most) {
            return int(number);
        }
    } catch (const std::invalid_argument &) {
    }
    throw BadSetting(key + " must be a number from " + std::to_string(least) + " to " + std::to_string(most));
}

bool switchFrom(const Properties &config, const std::string &key) {
    std::string text = lowerCase(trim(config.get(key, "")));
    if (!text.empty() && text != "true" && text != "false") {
        throw BadSetting(key + " must be true or false");
    }
    return text == "true";
}

std::string keyFrom(const Properties &config, const std::string &name) {
    std::string key = trim(config.get(name, ""));
    static const Pattern VALID("[A-Za-z0-9._-]{0,512}");
    if (!VALID.matches(key)) {
        throw BadSetting(name + " has characters that an API key can not have");
    }
    return key;
}

template <typename F>
auto orElse(F read, decltype(read()) fallback) {
    try {
        return read();
    } catch (const BadSetting &e) {
        logWarn("imdb.conf: " + std::string(e.what()));
        return fallback;
    }
}

int nextYear() {
    time_t now = time(nullptr);
    tm local{};
    localtime_r(&now, &local);
    return local.tm_year + 1901;
}

} // namespace

// ---- the configuration ----

Imdb::Settings::Settings(const Properties &config)
        : LookupSettings(config, "imdbbar", 5, 10), baseUrl(trim(config.get("url.base", "https://imdb.com"))) {
    while (baseUrl.ends_with("/")) {
        baseUrl.pop_back();
    }
    bool isRight = true;
    auto number = [&](const std::string &key, int fallback, int least, int most) {
        int value = orElse([&] { return numberFrom(config, key, fallback, least, most); }, -1);
        isRight &= value >= 0;
        return value < 0 ? fallback : value;
    };
    auto key = [&](const char *name) { return orElse([&] { return keyFrom(config, name); }, ""); };
    const int64_t hits = int64_t(number("search.cache.days", 7, 0, 365)) * 24 * 3600 * 1000;
    const int64_t misses = int64_t(number("search.cache.failed_minutes", 60, 0, 10080)) * 60 * 1000;
    const int perMinute = number("search.max_per_minute", 30, 1, 1000), timeout = number("search.timeout", 10, 1, 60);
    Fetcher get = [timeout](const std::string &url, const std::string &authorization) {
        return fetch(url, authorization, timeout);
    };
    std::string omdbKey = key("omdb.apikey");
    omdbKey = omdbKey.empty() ? key("search.omdb.apikey") : omdbKey;
    std::vector<std::string> words = config.list("filter");
    auto omdbLimit = std::make_shared<RateLimit>(perMinute);
    if (!omdbKey.empty()) {
        details = std::make_unique<OmdbDetails>(omdbKey, get, hits, misses, omdbLimit);
        ownTitleSearch = std::make_unique<MovieSearch>(omdbSource(omdbKey, get), Scoring(),
                ReleaseNameParser({}, words, nextYear()), hits, misses, omdbLimit);
    }
    try {
        if (!switchFrom(config, "search.enabled")) {
            return;
        }
        if (!isRight) {
            throw BadSetting("a number is wrong");
        }
        Scoring scoring{numberFrom(config, "search.min_score", 90, 1, 100),
                switchFrom(config, "search.accept_without_year"), switchFrom(config, "search.tvmovie")};
        std::vector<Pattern> tags;
        for (const std::string &tag : config.list("tag")) {
            try {
                tags.emplace_back(trim(tag), true);
            } catch (const PatternError &e) {
                throw BadSetting("tag." + std::to_string(tags.size() + 1) + ": " + e.what());
            }
        }
        const std::string omdb = keyFrom(config, "search.omdb.apikey"), tmdb = keyFrom(config, "search.tmdb.apikey");
        std::string name = lowerCase(trim(config.get("search.source", "")));
        name = !name.empty() ? name : !omdb.empty() ? "omdb" : !tmdb.empty() ? "tmdb" : "";
        if (name.empty()) {
            throw BadSetting("search.enabled needs search.source, search.omdb.apikey or search.tmdb.apikey");
        }
        if ((name == "omdb" && omdb.empty()) || (name == "tmdb" && tmdb.empty())) {
            throw BadSetting("search.source=" + name + " needs search." + name + ".apikey");
        }
        if (name != "omdb" && name != "tmdb" && name != "suggest") {
            throw BadSetting("search.source must be omdb, tmdb or suggest");
        }
        MovieSource source = name == "omdb" ? omdbSource(omdb, get) : name == "tmdb" ? tmdbSource(tmdb, get)
                                                                                      : suggestSource(get);
        nameSearch = std::make_unique<MovieSearch>(source, scoring, ReleaseNameParser(tags, words, nextYear()), hits,
                misses, name == "omdb" ? omdbLimit : std::make_shared<RateLimit>(perMinute));
        logInfo("Releases without an IMDB link are searched by name, with " + name);
    } catch (const BadSetting &e) {
        logWarn("Movies are not searched by the names of releases, imdb.conf: " + std::string(e.what()));
    }
}

Imdb::Imdb(Master &master, Find *find)
        : _releases(master), _master(master),
          _queue([this](const std::string &directory) {
              std::optional<Info> before = known(directory);
              lookUp(directory);
              std::optional<Info> info = known(directory);
              if (info && (!before || !before->isFound || imdbIdIn(before->url) != imdbIdIn(info->url))) {
                  announce(directory, *info);
              }
          }, [this] { return settings()->delay(); }) {
    if (find) {
        addOptions(*find);
    }
}

void Imdb::load(Host &host) {
    reload();
    Commands &commands = _master.commands;
    commands.after("STOR", 100, [this](Call &call, Reply &reply) {
        if (reply.code == 226 && call.transfer && isNfo(nameOf(call.transfer->path))) {
            std::string directory = parentOf(call.transfer->path);
            auto settings = this->settings();
            if (directory != "/" && isInSection(_master, directory, settings->raceSections)
                    && !settings->isExcluded(nameOf(directory))) {
                _queue.add(directory);
            }
        }
    });
    commands.after("MKD", 1000, [this](Call &call, Reply &reply) {
        std::string directory = resolvePath(call.session.directory(), call.argument);
        if (reply.code == 257 && canBeSearched(*settings(), directory)) {
            _queue.add(directory);
        }
    });
    commands.after("SITE PRE", 100, [this](Call &call, Reply &) {
        auto settings = this->settings();
        std::optional<Info> info = call.released.empty() ? std::nullopt : known(call.released);
        if (!call.released.empty() && canBeSearched(*settings, call.released)) {
            _queue.add(call.released);
        } else if (info && isInSection(_master, call.released, settings->raceSections)
                   && !settings->isExcluded(nameOf(call.released))) {
            announce(call.released, *info);
        }
    });
    for (const char *command : {"DELE", "SITE WIPE", "SITE FIND"}) {
        commands.after(command, 10, [this](Call &call, Reply &) {
            for (const Entry &entry : call.removed) {
                std::string directory = parentOf(entry.path);
                std::optional<Info> info = entry.isFile() && isNfo(entry.name) && _master.vfs.find(directory)
                        ? known(directory) : std::nullopt;
                if (info && !info->isFromSearch()) {
                    keep(directory, std::nullopt);
                }
            }
        });
    }
    commands.add("IMDB.doSITE_IMDB", [this](Call &call) { return show(call); });
    commands.add("IMDB.doSITE_CREATEIMDB", [this](Call &call) { return create(call); });
    commands.add("IMDB.doSITE_REMOVEIMDB", [this](Call &call) { return remove(call); });
    commands.add("IMDB.doSITE_IMDBQUEUE", [this](Call &call) {
        return Reply(200, call.session.format("imdb.queue", {{"size", std::to_string(_queue.size())}}));
    });
    host.addToListings([this](const std::string &path, const std::vector<plugin::File> &) {
        std::vector<plugin::File> bars;
        auto settings = this->settings();
        std::optional<Info> info = settings->hasBar ? known(path) : std::nullopt;
        if (info && info->isFound) {
            std::string name = _master.theme()->format("imdb.dir", valuesOf(*info, info->url, "0", "9999"));
            bars.push_back(barIn(_master, path, name, settings->barIsDirectory));
        }
        return bars;
    });
    _queue.start();
}

void Imdb::reload() {
    auto settings = std::make_shared<const Settings>(Properties::loadConfig("plugins/imdb.conf"));
    _isBlockLogged = false;
    std::lock_guard lock(_mutex);
    _settings = settings;
}

Imdb::SettingsPtr Imdb::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

// ---- what is kept with a release ----

Json Imdb::toJson(const Info &info) {
    auto number = [](const std::optional<int> &value) { return value ? Json(int64_t(*value)) : Json(); };
    auto text = [](const std::string &value) { return value.empty() ? Json() : Json(value); };
    Json json = Json::object(INFO_CLASS);
    json.set("_nfoFileName", text(info.nfoName));
    json.set("_nfoURL", text(info.url));
    json.set("_checksum", info.nfoChecksum);
    json.set("_title", info.title);
    json.set("_year", number(info.year));
    json.set("_language", info.language);
    json.set("_country", info.country);
    json.set("_director", info.director);
    json.set("_genres", info.genres);
    json.set("_plot", info.plot);
    json.set("_rating", number(info.rating));
    json.set("_votes", number(info.votes));
    json.set("_runtime", number(info.runtime));
    json.set("_foundMovie", info.isFound);
    json.set("_source", text(info.source));
    json.set("_score", number(info.score));
    return json;
}

Imdb::Info Imdb::infoFrom(const Json &json) {
    auto number = [&](const char *name) {
        const Json &value = json.at(name);
        return value.isNull() ? std::nullopt : std::optional(int(value.number()));
    };
    Info info;
    info.nfoName = json.string("_nfoFileName");
    info.url = json.string("_nfoURL");
    info.nfoChecksum = json.at("_checksum").number();
    info.title = json.string("_title");
    info.year = number("_year");
    info.language = json.string("_language");
    info.country = json.string("_country");
    info.director = json.string("_director");
    info.genres = json.string("_genres");
    info.plot = json.string("_plot");
    info.rating = number("_rating");
    info.votes = number("_votes");
    info.runtime = number("_runtime");
    info.isFound = json.at("_foundMovie").isTrue();
    info.source = json.string("_source");
    info.score = number("_score");
    return info;
}

std::optional<Imdb::Info> Imdb::known(const std::string &directory) const {
    try {
        std::optional<Json> json = _master.vfs.metadata(directory, INFO_CLASS, INFO_KEY);
        return json ? std::optional(infoFrom(*json)) : std::nullopt;
    } catch (const VfsError &) { // it is gone
        return std::nullopt;
    }
}

void Imdb::keep(const std::string &directory, const std::optional<Info> &info) {
    try {
        _master.vfs.setMetadata(directory, INFO_CLASS, INFO_KEY, info ? std::optional(toJson(*info)) : std::nullopt);
    } catch (const VfsError &e) {
        logDebug("The movie of " + directory + " can not be kept: " + e.what());
    }
}

void Imdb::announce(const std::string &directory, const Info &info) const {
    if (info.isFound) {
        Values values = valuesOf(info, info.url, "0", "9999");
        values["release"] = nameOf(directory);
        _master.announce("imdb", directory, [values](Announcer &to) { to.say("imdb.announce", values); });
    }
}

Values Imdb::valuesOf(const Movie &movie, const std::string &url, const char *noNumber, const char *noYear) {
    auto number = [noNumber](const std::optional<int> &value) { return value ? std::to_string(*value) : noNumber; };
    return {{"title", movie.title}, {"director", movie.director}, {"genres", movie.genres},
            {"language", movie.language}, {"country", movie.country}, {"plot", movie.plot},
            {"rating", movie.rating ? decimal(*movie.rating) : noNumber}, {"votes", number(movie.votes)},
            {"year", movie.year ? std::to_string(*movie.year) : noYear}, {"url", url}, {"runtime", number(movie.runtime)}};
}

// ---- looking it up ----

bool Imdb::canBeSearched(const Settings &settings, const std::string &directory) const {
    std::string name = nameOf(directory);
    return settings.nameSearch && isInSection(_master, directory, settings.raceSections) && !settings.isExcluded(name)
            && isReleaseName(name) && settings.nameSearch->isMovie(name) && _master.vfs.find(directory)
            && !known(directory);
}

void Imdb::lookUp(const std::string &directory) {
    std::optional<Entry> entry = _master.vfs.find(directory);
    if (!entry || !entry->isDirectory()) {
        return;
    }
    auto settings = this->settings();
    if (std::optional<Info> info = current(directory)) {
        if (!info->isFound && !complete(*settings, *info)) {
            logDebug("The movie of " + directory + " stays unknown for now");
        } else if (info->isFound) {
            keep(directory, info);
        }
        return;
    }
    if (!canBeSearched(*settings, directory)) {
        return;
    }
    MovieSearch::Outcome outcome = settings->nameSearch->byRelease(nameOf(directory));
    Info info;
    info.source = "search";
    info.url = settings->urlOf(outcome.id);
    info.score = outcome.score;
    bool isBusy = outcome.status == MovieSearch::Outcome::Busy
            || (outcome.status == MovieSearch::Outcome::Found && !complete(*settings, info));
    if (isBusy) {
        _queue.add(directory);
    } else if (info.isFound && !known(directory)) {
        keep(directory, info);
    }
}

std::optional<Imdb::Info> Imdb::current(const std::string &directory) {
    std::optional<Info> info = known(directory);
    if (info && !info->isFromSearch()) {
        std::optional<Entry> nfo = info->nfoName.empty() ? std::nullopt
                                                         : _master.vfs.find(joinPath(directory, info->nfoName));
        if (nfo && nfo->isFile() && nfo->checksum == info->nfoChecksum) {
            return info;
        }
        keep(directory, std::nullopt);
        info.reset();
    }
    std::optional<Info> ofNfo = fromNfo(directory);
    if (!ofNfo) {
        return info;
    }
    if (info) { // the .nfo is right, and it may agree with the search
        ofNfo->source = "nfo";
        if (info->isFound && imdbIdIn(info->url) == imdbIdIn(ofNfo->url)) {
            static_cast<Movie &>(*ofNfo) = *info;
            ofNfo->score = info->score;
            ofNfo->isFound = true;
        } else {
            logInfo("The .nfo of " + directory + " has another movie than the search found: " + ofNfo->url);
        }
    }
    return ofNfo;
}

std::optional<Imdb::Info> Imdb::fromNfo(const std::string &directory) {
    for (const Entry &file : _master.vfs.list(directory)) {
        if (!file.isFile() || !hasExtension(file.name, ".nfo") || file.uploading) {
            continue;
        }
        try {
            java::ValuePtr answer = _releases.ask(file, "iMDBFile");
            java::ValuePtr found = answer && answer->fields.count("_imdb") ? answer->fields.at("_imdb") : nullptr;
            java::ValuePtr url = found && found->fields.count("_nfoURL") ? found->fields.at("_nfoURL") : nullptr;
            if (url && !imdbIdIn(url->text).empty()) {
                Info info;
                info.nfoName = file.name;
                info.nfoChecksum = found->numbers["_checksum"];
                info.url = "https://imdb.com/title/" + imdbIdIn(url->text);
                return info;
            }
        } catch (const std::runtime_error &e) {
            logWarn("No slave tells the IMDB link of " + file.path + ": " + e.what());
        }
    }
    return std::nullopt;
}

bool Imdb::complete(const Settings &settings, Info &info) {
    bool isBusy = false;
    if (std::optional<Movie> movie = movieAt(settings, info.url, isBusy)) {
        static_cast<Movie &>(info) = *movie;
        info.isFound = true;
    }
    return !isBusy;
}

std::optional<Movie> Imdb::movieAt(const Settings &settings, const std::string &link, bool &isBusy) {
    if (settings.details) {
        return settings.details->get(imdbIdIn(link), isBusy);
    }
    const std::string url = settings.urlOf(imdbIdIn(link));
    std::string problem;
    try {
        std::string page = fetch(url + "/reference");
        if (!trim(page).empty()) {
            return movieFromPage(page);
        }
        problem = "it sent an empty page";
    } catch (const HttpStatusError &e) {
        if (e.status != 202 && e.status != 403 && e.status != 429) {
            logWarn("No movie at " + url + ": " + e.what());
            return std::nullopt;
        }
        problem = e.what();
    } catch (const std::runtime_error &e) {
        logWarn("No movie at " + url + ": " + e.what());
        return std::nullopt;
    }
    std::string message = "IMDB does not answer this server (" + url + ": " + problem + "), set omdb.apikey in imdb.conf";
    _isBlockLogged.exchange(true) ? logDebug(message) : logWarn(message + ". Logged once until the next reload");
    return std::nullopt;
}

// ---- commands ----

/** SITE IMDB [-v] <title> [year] */
Reply Imdb::show(Call &call) {
    if (call.argument.empty()) {
        throw ImproperUsage();
    }
    auto settings = this->settings();
    std::string text = trim(call.argument);
    bool isVerbose = lowerCase(text).starts_with("-v");
    text = trim(settings->withoutFiltered(trim(isVerbose ? text.substr(2) : text)));

    std::string problem = "notfound.nosearch", url;
    std::optional<Movie> movie;
    if (MovieSearch *search = settings->titleSearch()) {
        MovieSearch::Outcome outcome = search->byTitle(text);
        bool isBusy = outcome.status == MovieSearch::Outcome::Busy;
        if (outcome.status == MovieSearch::Outcome::Found) {
            url = settings->urlOf(outcome.id);
            movie = movieAt(*settings, url, isBusy);
        }
        problem = isBusy ? "notfound.busy" : "notfound";
    }
    Reply reply = replies::ok();
    if (!movie) {
        addText(reply, call.session.format(problem, {{"searchstr", text}}));
        return reply;
    }
    const std::string suffix = isVerbose ? ".verbose" : "";
    Values values = valuesOf(*movie, url, "0", "9999");
    values["searchstr"] = text;
    values["release"] = settings->searchesReleases ? releasesOf(call, *settings, *movie, "announce.release" + suffix) : "";
    addText(reply, trim(call.session.format("announce" + suffix, values)));
    return reply;
}

std::string Imdb::releasesOf(Call &call, const Settings &settings, const Movie &movie, const std::string &key) {
    User user = call.account();
    auto isTitle = Find::wordsIn(movie.title);
    auto count = [&](const std::vector<std::string> &sections) {
        size_t found = 0;
        for (const std::string &name : sections) {
            std::optional<Section> section = _master.sections()->named(trim(name), _master.vfs);
            if (!section || section->path == "/" || !_master.vfs.find(section->path)) {
                continue;
            }
            _master.files.walk(_master.vfs.get(section->path), [&](const Entry &entry) {
                std::optional<Info> info = entry.isDirectory() ? known(entry.path) : std::nullopt;
                found += info && info->isFound && info->year == movie.year && isTitle(info->title)
                        && !_master.files.isHidden(user, entry.path, true);
            });
        }
        return found;
    };
    size_t hd = count(settings.hdSections), sd = count(settings.sdSections);
    return call.session.format(key, {{"foundHD", hd ? "Yes" : "No"}, {"foundSD", sd ? "Yes" : "No"},
                                     {"results", std::to_string(hd + sd)}});
}

std::vector<Entry> Imdb::nfosBelow(Call &call, const std::string &directory) const {
    std::vector<Entry> found;
    User user = call.account();
    _master.files.walk(_master.vfs.get(directory), [&](const Entry &entry) {
        if (entry.isFile() && hasExtension(entry.name, ".nfo") && !_master.files.isHidden(user, entry.path, false)) {
            found.push_back(entry);
        }
    });
    return found;
}

/** SITE CREATEIMDB [path] */
Reply Imdb::create(Call &call) {
    std::string directory;
    try {
        directory = directoryOf(call);
    } catch (const VfsError &) {
        return {500, "Failed getting path, invalid or no permission!"};
    }
    std::vector<Entry> nfos = nfosBelow(call, directory);
    if (nfos.empty()) {
        return {500, "No nfo files found, aborting"};
    }
    auto settings = this->settings();
    auto format = [&](const std::string &key, const std::string &path) {
        return call.session.format("createimdb." + key, {{"dirname", nameOf(path)}, {"dirpath", path}});
    };
    printText(call, format("start", directory));
    std::set<std::string> done;
    for (const Entry &nfo : nfos) {
        std::string release = parentOf(nfo.path);
        if (call.session.isAborted()) {
            return {200, format("aborted", directory)};
        }
        if (!isInSection(_master, release, settings->raceSections) || !_master.vfs.find(release)
                || !done.insert(release).second) {
            continue;
        }
        std::optional<Info> info = current(release);
        if (!info) {
            continue;
        }
        if (info->isFound) {
            keep(release, info);
            printText(call, format("cache", release));
            continue;
        }
        complete(*settings, *info);
        if (info->isFound) {
            keep(release, info);
        }
        printText(call, format(info->isFound ? "add" : "fail", release));
        if (!_queue.pause()) {
            return {200, format("aborted", directory)};
        }
    }
    return {200, format(call.session.isAborted() ? "aborted" : "complete", directory)};
}

/** SITE REMOVEIMDB [path] */
Reply Imdb::remove(Call &call) {
    std::string directory;
    try {
        directory = directoryOf(call);
    } catch (const VfsError &) {
        return {500, "Failed getting path, invalid or no permission!"};
    }
    std::vector<Entry> nfos = nfosBelow(call, directory);
    if (nfos.empty()) {
        return {500, "No nfo files found, aborting"};
    }
    auto format = [&](const std::string &key, const std::string &path) {
        return call.session.format("removeimdb." + key, {{"dirname", nameOf(path)}, {"dirpath", path}});
    };
    printText(call, format("start", directory));
    for (const Entry &nfo : nfos) {
        std::string release = parentOf(nfo.path);
        if (!call.session.isAborted() && known(release)) {
            keep(release, std::nullopt);
            printText(call, format("remove", release));
        }
    }
    return {200, format(call.session.isAborted() ? "aborted" : "complete", directory)};
}

// ---- for SITE FIND ----

std::string Imdb::describe(const Entry &directory) const {
    const std::string line(41, '#');
    std::optional<Info> info = known(directory.path);
    if (!info || !info->isFound) {
        return line + "\nNO IMDB INFO FOUND FOR: " + directory.path;
    }
    auto number = [](const std::optional<int> &value) { return value ? std::to_string(*value) : "-"; };
    return line + "\n# Title # - " + info->title + "\n# Year # - " + number(info->year) + "\n# Runtime # - "
            + number(info->runtime) + " min\n# Language # - " + info->language + "\n# Country # - " + info->country
            + "\n# Director # - " + info->director + "\n# Genres # - " + info->genres + "\n# Plot #\n"
            + wrapped(info->plot, 70) + "\n# Rating # - " + (info->rating ? decimal(*info->rating) + "/10" : "-")
            + "\n# Votes # - " + number(info->votes) + "\n# URL # - " + info->url;
}

void Imdb::addOptions(Find &find) {
    using IsMatch = std::function<bool(const Movie &)>;
    auto add = [&](const std::string &name, const std::string &help, std::function<IsMatch(const std::string &)> make) {
        find.add("imdb" + name, {help, true, [this, make](Find::Query &query, const Find::Words &words) {
            query.type = Entry::Directory;
            query.conditions.push_back([this, isMatch = make(join(words, " "))](const Entry &entry) {
                std::optional<Info> info = known(entry.path);
                return info && info->isFound && isMatch(*info);
            });
        }});
    };
    const std::string releases = "Search for imdb releases that ";
    auto addText = [&](const std::string &name, const std::string &help, std::string Movie::*field) {
        add(name, "<name> # " + help, [field](const std::string &text) -> IsMatch {
            return [field, isMatch = Find::wordsIn(text)](const Movie &movie) { return isMatch(movie.*field); };
        });
    };
    addText("title", "Search for imdb releases matching provided name", &Movie::title);
    addText("director", releases + "are directed by provided name", &Movie::director);
    addText("genres", releases + "have provided genre name", &Movie::genres);
    for (auto &[name, field] : std::initializer_list<std::pair<std::string, std::optional<int> Movie::*>>{
             {"votes", &Movie::votes}, {"rating", &Movie::rating}, {"year", &Movie::year}, {"runtime", &Movie::runtime}}) {
        add(name, "<min " + name + ">:<max " + name + "> # " + releases + "fall between min " + name + " and max " + name,
            [field = field](const std::string &text) -> IsMatch {
                auto parse = [isRating = field == &Movie::rating](const std::string &number) -> int64_t {
                    std::string digits = replaced(replaced(number, ",", ""), ".", "");
                    try { // 7.5 is kept as 75, and 7 is 7.0
                        int64_t value = parseLong(digits);
                        return isRating && digits == number && value <= 10 ? value * 10 : value;
                    } catch (const std::invalid_argument &) {
                        throw Find::BadArgument("Invalid number: " + number);
                    }
                };
                Find::Range range = Find::rangeOf(text, parse, 0);
                return [field, range](const Movie &movie) {
                    return movie.*field && *(movie.*field) >= range.first && *(movie.*field) <= range.second;
                };
            });
    }
    find.addText("printimdb", [this](const Entry &entry) { return describe(entry); });
}

} // namespace drftpd
