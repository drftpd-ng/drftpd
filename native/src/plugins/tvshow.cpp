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
#include "tvshow.h"

#include "pattern.h"
#include "plaintext.h"
#include "sections.h"
#include "util.h"

#include <algorithm>
#include <chrono>

#if __cpp_lib_chrono >= 201907L || _GLIBCXX_RELEASE >= 13 // GCC 13 has them, without the macro for it
#define HAS_TIME_ZONES 1
#endif

namespace drftpd {

namespace {

constexpr const char *SHOW_CLASS = "org.drftpd.tvmaze.master.metadata.TvMazeInfo";
constexpr const char *EPISODE_CLASS = "org.drftpd.tvmaze.master.metadata.TvEpisode";

std::string textIn(const Json &json, const char *name) {
    const Json &value = json.at(name);
    return value.kind() == Json::String || value.kind() == Json::Number ? value.text() : "";
}

int numberIn(const Json &json, const char *name) {
    return int(std::clamp<int64_t>(json.at(name).number(), INT32_MIN, INT32_MAX));
}

const Json &networkOf(const Json &show) {
    const Json &network = show.at("network");
    return network.kind() == Json::Object ? network : show.at("webChannel");
}

std::string shortened(const std::string &text) {
    return text.size() <= 250 ? text : text.substr(0, 247) + "...";
}

} // namespace

// ---- searches ----

ShowQuery ShowQuery::parse(const std::string &text) {
    static const Pattern EPISODE("(.*)[\\s.|]s(\\d{1,4})\\.?(?:e(\\d{1,5}))?(?!\\d).*", true);
    static const Pattern CROSS("(.*)[\\s.|](\\d{1,4})x(\\d{1,5})(?!\\d).*", true);
    static const Pattern YEAR("(.*)[\\s.|](\\d{4})(?:[\\s.|].*)?");
    static const Pattern COUNTRY("(.*)[\\s.|](uk|gb|us|ca|au)(?:[\\s.|].*)?", true);
    ShowQuery query{trim(text), "", ""};
    for (const Pattern *pattern : {&EPISODE, &CROSS}) {
        if (auto groups = pattern->groups(query.title)) {
            query.title = trim((*groups)[1]);
            query.season = std::stoi((*groups)[2]);
            query.episode = (*groups)[3].empty() ? -1 : std::stoi((*groups)[3]);
            break;
        }
    }
    const std::string all = query.title;
    if (auto groups = YEAR.groups(all)) {
        query.year = (*groups)[2];
        query.title = (*groups)[1];
    }
    if (auto groups = COUNTRY.groups(all)) {
        query.country = lowerCase((*groups)[2]);
        query.country = query.country == "uk" || query.country == "gb" ? "GB" : query.country == "us" ? "US"
                : query.country == "ca" ? "CA" : "AU";
        query.title = (*groups)[1].size() < query.title.size() ? (*groups)[1] : query.title;
    }
    query.title = trim(query.title);
    return query;
}

std::string bestShow(const Json &results, const ShowQuery &query) {
    if (results.kind() != Json::Array) {
        return "";
    }
    for (const Json &result : results.items()) {
        const Json &show = result.at("show");
        std::string premiered = textIn(show, "premiered"), country = textIn(networkOf(show).at("country"), "code");
        bool isWrongYear = !query.year.empty() && !premiered.empty() && !premiered.starts_with(query.year);
        bool isWrongCountry = !query.country.empty() && !country.empty() && country != query.country;
        if (!isWrongYear && !isWrongCountry && !textIn(show, "id").empty()) {
            return textIn(show, "id");
        }
    }
    return "";
}

Episode episodeFrom(const Json &json) {
    Episode episode;
    episode.id = numberIn(json, "id");
    episode.season = numberIn(json, "season");
    episode.number = numberIn(json, "number");
    episode.runtime = numberIn(json, "runtime");
    episode.url = textIn(json, "url");
    episode.name = textIn(json, "name");
    episode.aired = textIn(json, "airstamp");
    episode.aired = episode.aired.empty() ? "1900-01-01T01:00:00-04:00" : episode.aired;
    episode.summary = textOfHtml(textIn(json, "summary"));
    return episode;
}

Show showFrom(const Json &json, const ShowQuery &query) {
    Show show;
    show.id = numberIn(json, "id");
    show.runtime = numberIn(json, "runtime");
    show.url = textIn(json, "url");
    show.name = textIn(json, "name");
    show.type = textIn(json, "type");
    show.language = textIn(json, "language");
    show.status = textIn(json, "status");
    show.premiered = textIn(json, "premiered");
    show.premiered = show.premiered.empty() ? "1900-01-01" : show.premiered;
    show.summary = textOfHtml(textIn(json, "summary"));
    if (const Json &network = networkOf(json); network.kind() == Json::Object) {
        show.network = textIn(network, "name");
        show.country = textIn(network.at("country"), "name");
        show.country = show.country.empty() ? "Unknown Country" : show.country;
    }
    if (const Json &genres = json.at("genres"); genres.kind() == Json::Array) {
        for (const Json &genre : genres.items()) {
            show.genres.push_back(genre.text());
        }
    }
    if (const Json &episodes = json.at("_embedded").at("episodes"); episodes.kind() == Json::Array && query.season >= 0) {
        for (const Json &one : episodes.items()) {
            Episode episode = episodeFrom(one);
            if (episode.season == query.season && (query.episode < 0 || episode.number == query.episode)) {
                show.episodes.push_back(episode);
            }
        }
        std::stable_sort(show.episodes.begin(), show.episodes.end(),
                         [](const Episode &a, const Episode &b) { return a.number < b.number; });
    }
    return show;
}

std::string episodeLink(const Json &show, const char *name) {
    return textIn(show.at("_links").at(name), "href");
}

// ---- kept with a directory ----

static Json toJson(const Episode &episode) {
    Json json = Json::object(EPISODE_CLASS);
    json.set("_id", int64_t(episode.id));
    json.set("_url", episode.url);
    json.set("_name", episode.name);
    json.set("_season", int64_t(episode.season));
    json.set("_number", int64_t(episode.number));
    json.set("_airdate", episode.aired);
    json.set("_runtime", int64_t(episode.runtime));
    json.set("_summary", episode.summary);
    return json;
}

static Json arrayOf(const std::string &type, std::vector<Json> items) {
    return Json::collection("[L" + type + ";", std::move(items));
}

Json toJson(const Show &show) {
    std::vector<Json> genres(show.genres.begin(), show.genres.end()), episodes;
    for (const Episode &episode : show.episodes) {
        episodes.push_back(toJson(episode));
    }
    auto optional = [](const std::optional<Episode> &episode) { return episode ? toJson(*episode) : Json(); };
    Json json = Json::object(SHOW_CLASS);
    json.set("_id", int64_t(show.id));
    json.set("_url", show.url);
    json.set("_name", show.name);
    json.set("_type", show.type);
    json.set("_language", show.language);
    json.set("_genres", arrayOf("java.lang.String", std::move(genres)));
    json.set("_status", show.status);
    json.set("_runtime", int64_t(show.runtime));
    json.set("_premiered", show.premiered);
    json.set("_network", show.network);
    json.set("_country", show.country);
    json.set("_summary", show.summary);
    json.set("_prevEP", optional(show.previous));
    json.set("_nextEP", optional(show.next));
    json.set("_epList", arrayOf(EPISODE_CLASS, std::move(episodes)));
    return json;
}

static std::optional<Episode> keptEpisode(const Json &json) {
    if (json.isNull()) {
        return std::nullopt;
    }
    return Episode{numberIn(json, "_id"), numberIn(json, "_season"), numberIn(json, "_number"),
            numberIn(json, "_runtime"), textIn(json, "_url"), textIn(json, "_name"), textIn(json, "_airdate"),
            textIn(json, "_summary")};
}

Show keptShow(const Json &json) {
    Show show{numberIn(json, "_id"), numberIn(json, "_runtime"), textIn(json, "_url"), textIn(json, "_name"),
            textIn(json, "_type"), textIn(json, "_language"), textIn(json, "_status"), textIn(json, "_premiered"),
            textIn(json, "_network"), textIn(json, "_country"), textIn(json, "_summary"), {},
            keptEpisode(json.at("_prevEP")), keptEpisode(json.at("_nextEP")), {}};
    for (const Json &genre : json.at("_genres").items()) {
        show.genres.push_back(genre.text());
    }
    for (const Json &one : json.at("_epList").items()) {
        if (std::optional<Episode> episode = keptEpisode(one)) {
            show.episodes.push_back(*episode);
        }
    }
    return show;
}

// ---- times ----

std::optional<int64_t> isoTime(const std::string &text) {
    using namespace std::chrono;
    static const Pattern ISO("(\\d{4})-(\\d\\d)-(\\d\\d)(?:T(\\d\\d):(\\d\\d)(?::(\\d\\d)(?:\\.\\d+)?)?(Z|[+-]\\d\\d:\\d\\d))?");
    auto groups = ISO.groups(text);
    if (!groups) {
        return std::nullopt;
    }
    auto number = [&](size_t i) { return (*groups)[i].empty() ? 0 : std::stoi((*groups)[i]); };
    year_month_day date{year(number(1)), month(unsigned(number(2))), day(unsigned(number(3)))};
    if (!date.ok()) {
        return std::nullopt;
    }
    int64_t seconds = int64_t(sys_days(date).time_since_epoch().count()) * 86400 + number(4) * 3600 + number(5) * 60
            + number(6);
    if (const std::string &offset = (*groups)[7]; offset.size() == 6) {
        int east = std::stoi(offset.substr(1, 2)) * 3600 + std::stoi(offset.substr(4)) * 60;
        seconds -= offset[0] == '-' ? -east : east;
    }
    return seconds;
}

std::string ShowDates::age(int64_t from, int64_t to) {
    using namespace std::chrono;
    if (from > to) {
        std::swap(from, to);
    }
    auto split = [](int64_t time) {
        sys_days day = floor<days>(sys_seconds(seconds(time)));
        return std::pair(year_month_day(day), time - int64_t(day.time_since_epoch().count()) * 86400);
    };
    auto [first, firstTime] = split(from);
    auto [last, lastTime] = split(to);
    int total = (int(last.year()) - int(first.year())) * 12 + int(unsigned(last.month())) - int(unsigned(first.month()));
    total -= std::pair(last.day(), lastTime) < std::pair(first.day(), firstTime);
    year_month_day back = last - months(total);
    back = back.ok() ? back : year_month_day(back.year() / back.month() / std::chrono::last);
    int64_t rest = std::max<int64_t>(0, int64_t(sys_days(back).time_since_epoch().count()) * 86400 + lastTime - from);
    std::string text;
    auto add = [&text](int64_t number, const char *unit) {
        text += number > 0 ? std::to_string(number) + unit : "";
    };
    add(total / 12, "y");
    add(total % 12, "m");
    add(rest / (7 * 86400), "w");
    add(rest / 86400 % 7, "d");
    int64_t hours = rest / 3600 % 24, minutes = rest / 60 % 60;
    text += hours + minutes > 0 ? " " : "";
    add(hours, "h");
    add(minutes, "m");
    return text.empty() ? "0" : text;
}

ShowDates::ShowDates(const std::string &date, const std::string &time, const std::string &zone)
        : _date(date), _time(time), _zone(trim(zone)) {
    DatePattern(_date, true), DatePattern(_time, true); // they throw for a wrong one
    static const Pattern OFFSET("Z|UTC|GMT|(?:UTC|GMT)?[+-]\\d\\d?(?::?\\d\\d)?");
    if (!_zone.empty() && !OFFSET.matches(_zone)) {
#if HAS_TIME_ZONES
        std::chrono::locate_zone(_zone);
#else
        throw std::runtime_error("only time zones like -05:00 are known here, not " + _zone);
#endif
    }
}

/** How far the zone is east of UTC then, in seconds. */
static int64_t offsetAt(const std::string &zone, [[maybe_unused]] int64_t time) {
    size_t sign = zone.find_first_of("+-");
    if (zone == "Z" || zone == "UTC" || zone == "GMT") {
        return 0;
    }
#if HAS_TIME_ZONES
    if (sign == std::string::npos || zone.find('/') != std::string::npos) {
        return std::chrono::locate_zone(zone)->get_info(std::chrono::sys_seconds(std::chrono::seconds(time))).offset.count();
    }
#endif
    std::string digits = replaced(zone.substr(sign + 1), ":", "");
    int64_t minutes = digits.size() > 2 ? std::stoi(digits.substr(digits.size() - 2)) : 0;
    int64_t hours = std::stoi(digits.size() > 2 ? digits.substr(0, digits.size() - 2) : digits);
    return (zone[sign] == '-' ? -60 : 60) * (hours * 60 + minutes);
}

std::string ShowDates::format(const std::string &aired, bool isTime) const {
    std::optional<int64_t> time = isoTime(aired);
    if (!time) {
        return aired;
    }
    bool isDay = aired.size() == 10; // the same in every time zone
    time_t seconds = time_t(*time + (_zone.empty() || isDay ? 0 : offsetAt(_zone, *time)));
    tm fields{};
    _zone.empty() && !isDay ? localtime_r(&seconds, &fields) : gmtime_r(&seconds, &fields);
    return DatePattern(isTime ? _time : _date, true).format(fields);
}

void ShowDates::add(Values &values, const std::string &prefix, const Episode &episode) const {
    std::string number = std::to_string(episode.number);
    values[prefix + "id"] = std::to_string(episode.id);
    values[prefix + "url"] = episode.url;
    values[prefix + "name"] = episode.name;
    values[prefix + "season"] = std::to_string(episode.season);
    values[prefix + "number"] = number.size() == 1 ? "0" + number : number;
    values[prefix + "airdate"] = format(episode.aired, false);
    values[prefix + "airtime"] = format(episode.aired, true);
    values[prefix + "runtime"] = std::to_string(episode.runtime);
    values[prefix + "summary"] = shortened(episode.summary);
    std::optional<int64_t> time = isoTime(episode.aired);
    values[prefix + "age"] = time ? age(*time, nowMillis() / 1000) : "?";
}

Values ShowDates::valuesOf(const Show &show) const {
    if (show.episodes.size() == 1) {
        return valuesOf(show, show.episodes[0]);
    }
    Values values{{"id", std::to_string(show.id)}, {"tvurl", show.url}, {"tvname", show.name}, {"type", show.type},
            {"language", show.language}, {"genres", join(show.genres, " | ")}, {"status", show.status},
            {"runtime", std::to_string(show.runtime)}, {"premiered", format(show.premiered, false)},
            {"network", show.network}, {"country", show.country}, {"summary", shortened(show.summary)}};
    if (show.previous) {
        add(values, "prevep", *show.previous);
    }
    if (show.next) {
        add(values, "nextep", *show.next);
    }
    return values;
}

Values ShowDates::valuesOf(const Show &show, const Episode &episode) const {
    Show plain = show;
    plain.episodes.clear();
    Values values = valuesOf(plain);
    add(values, "ep", episode);
    return values;
}

} // namespace drftpd
