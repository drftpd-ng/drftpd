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
#include "moviesearch.h"

#include "http.h"
#include "plaintext.h"

#include <algorithm>
#include <set>

namespace drftpd {

namespace {

constexpr const char *TAGS =
        "480p|576p|720p|1080p|1080i|2160p|4320p|4k|uhd|bluray|blu-ray|bdrip|brrip|bdremux|remux|"
        "web|web-?dl|web-?rip|hdtv|pdtv|dvdrip|dvdr|dvd|dvd5|dvd9|hddvd|hdrip|dvdscr|screener|telesync|telecine|"
        "xvid|divx|x264|x265|h\\.?264|h\\.?265|hevc|avc|av1|"
        "repack|rerip|proper|internal|limited|extended|unrated|remastered|dc|uncut|theatrical|imax|"
        "subbed|dubbed|multi|multisubs|subpack|ac3|dts|aac|truehd|atmos|hdr|hdr10|dovi|"
        "german|french|truefrench|vff|vfq|spanish|italian|dutch|swedish|danish|norwegian|finnish|"
        "polish|russian|japanese|korean|chinese|hindi|nordic|readnfo|dirfix|nfofix|syncfix|samplefix|proof|3d|hsbs|ntsc";
constexpr const char *OMDB = "www.omdbapi.com", *TMDB = "api.themoviedb.org", *SUGGEST = "v3.sg.media-imdb.com";
constexpr const char *UNKNOWN = "N|A";

bool isDigits(std::string_view text) {
    return !text.empty() && text.find_first_not_of("0123456789") == std::string_view::npos;
}

bool hasLetterOrDigit(const std::string &text) {
    return std::any_of(text.begin(), text.end(), [](char c) { return (c & 0x80) != 0 || isalnum(uint8_t(c)); });
}

std::vector<std::string> wordsIn(const std::string &text, const std::string &separators) {
    std::vector<std::string> words;
    for (size_t pos = 0; (pos = text.find_first_not_of(separators, pos)) != std::string::npos;) {
        size_t end = std::min(text.find_first_of(separators, pos), text.size());
        words.push_back(text.substr(pos, end - pos));
        pos = end;
    }
    return words;
}

std::optional<int> yearIn(const std::string &text) {
    return text.size() >= 4 && isDigits(std::string_view(text).substr(0, 4)) ? std::optional(std::stoi(text.substr(0, 4)))
                                                                             : std::nullopt;
}

/** A text, number or boolean; empty when it is missing. */
std::string valueIn(const Json &object, const char *name) {
    const Json &value = object.at(name);
    return value.kind() == Json::Object || value.kind() == Json::Array ? "" : value.text();
}

Json parseObject(const std::string &body, const std::string &host) {
    try {
        Json json = Json::parse(body);
        if (json.kind() == Json::Object) {
            return json;
        }
    } catch (const JsonError &) {
    }
    throw std::runtime_error(host + ": the answer is not the expected JSON");
}

/** The error of an answer of OMDb; throws it, unless it only says that there is no such movie. */
bool isOmdbError(const Json &json) {
    if (!equalsIgnoreCase(valueIn(json, "Response"), "False")) {
        return false;
    }
    std::string error = valueIn(json, "Error");
    if (error.empty() || error.find("not found") != std::string::npos || error.find("Too many results") != std::string::npos
            || error.find("Incorrect IMDb ID") != std::string::npos) {
        return true;
    }
    throw std::runtime_error(std::string(OMDB) + ": " + error.substr(0, 100));
}

} // namespace

bool isImdbId(const std::string &id) {
    return id.size() >= 9 && id.size() <= 12 && id.starts_with("tt") && isDigits(std::string_view(id).substr(2));
}

std::string imdbIdIn(const std::string &url) {
    size_t start = url.find("/title/tt");
    if (start == std::string::npos) {
        return "";
    }
    start += 7;
    size_t end = std::min(url.find_first_not_of("0123456789", start + 2), url.size());
    return end > start + 2 ? url.substr(start, end - start) : "";
}

// ---- the names of releases ----

ReleaseNameParser::ReleaseNameParser(std::vector<Pattern> tags, std::vector<std::string> filters, int lastYear)
        : _tags(std::move(tags)), _lastYear(lastYear) {
    _tags.emplace_back(TAGS, true);
    for (const std::string &filter : filters) {
        _filters.emplace_back("\\b(?:" + filter + ")\\b", true);
    }
}

bool ReleaseNameParser::isTag(const std::string &word) const {
    return std::any_of(_tags.begin(), _tags.end(), [&](const Pattern &tag) { return tag.matches(word); });
}

bool ReleaseNameParser::isYear(const std::string &word) const {
    return word.size() == 4 && isDigits(word) && (word.starts_with("19") || word.starts_with("20"))
            && std::stoi(word) <= _lastYear;
}

std::optional<MovieTitle> ReleaseNameParser::parse(const std::string &name) const {
    static const Pattern TV("s\\d{1,3}(?:e\\d{1,4})*|s\\d{1,3}d\\d{1,2}|\\d{1,2}x\\d{2,3}|e\\d{2,4}", true);
    const std::string separators = "._ \t";
    std::string body = trim(name);
    size_t dash = body.rfind('-');
    if (dash != std::string::npos && dash > 0 && dash + 1 < body.size()
            && body.find_first_of(separators, dash) == std::string::npos) {
        body.resize(dash); // the group
    }
    std::vector<std::string> words = wordsIn(body, separators);
    for (size_t i = 0; i < words.size(); i++) {
        auto isTwoDigits = [&](size_t j) { return words[j].size() == 2 && isDigits(words[j]); };
        if (TV.matches(words[i]) || (i + 2 < words.size() && isYear(words[i]) && isTwoDigits(i + 1) && isTwoDigits(i + 2))) {
            return std::nullopt;
        }
    }
    size_t firstTag = 1, year = 0;
    while (firstTag < words.size() && !isTag(words[firstTag])) {
        firstTag++;
    }
    for (size_t i = 1; i < std::min(firstTag, words.size()); i++) {
        year = isYear(words[i]) ? i : year;
    }
    for (size_t i = 1; year == 0 && i < words.size(); i++) { // after a tag that may be a part of the title
        if (isYear(words[i]) && (i + 1 == words.size() || isTag(words[i + 1]))) {
            year = i;
        }
    }
    size_t end = year != 0 ? year : firstTag;
    if (words.empty() || end >= words.size()) {
        return std::nullopt;
    }
    std::string title = join({words.begin(), words.begin() + long(end)}, " ");
    for (const Pattern &filter : _filters) {
        title = filter.replaceAll(title, "");
    }
    title = join(wordsIn(title, " "), " ");
    if (!hasLetterOrDigit(title)) {
        return std::nullopt;
    }
    return MovieTitle{title, year != 0 ? std::optional(std::stoi(words[year])) : std::nullopt};
}

// ---- which one it is ----

std::string normalizedTitle(const std::string &title) {
    std::string text;
    size_t pos = 0;
    while (pos < title.size()) { // apostrophes: "Ocean's" is one word
        uint32_t c = nextCodePoint(title, pos);
        if (c == '&') {
            text += " and ";
        } else if (c != '\'' && c != 0x2019 && c != '`') {
            appendUtf8(text, c);
        }
    }
    std::string result;
    for (char c : withoutAccents(text, " ")) {
        bool isPart = isalnum(uint8_t(c)) != 0;
        if (isPart) {
            result += char(tolower(uint8_t(c)));
        } else if (!result.empty() && result.back() != ' ') {
            result += ' ';
        }
    }
    result = trim(result);
    return result.starts_with("the ") ? result.substr(4) : result;
}

std::optional<int> Scoring::score(const MovieTitle &wanted, const FoundMovie &candidate) const {
    if (candidate.type != FoundMovie::Movie && !(allowsTvMovies && candidate.type == FoundMovie::TvMovie)) {
        return std::nullopt;
    }
    std::string a = normalizedTitle(wanted.title), b = normalizedTitle(candidate.title);
    int score = 0;
    if (!a.empty() && replaced(a, " ", "") == replaced(b, " ", "")) {
        score = EXACT_TITLE;
    } else if (!a.empty() && !b.empty()) {
        std::vector<std::string> first = wordsIn(a, " "), second = wordsIn(b, " ");
        std::set<std::string> ofA(first.begin(), first.end()), all = ofA, ofB(second.begin(), second.end());
        all.insert(ofB.begin(), ofB.end());
        size_t common = ofA.size() + ofB.size() - all.size();
        score = int(common * SIMILAR_TITLE / all.size());
    }
    if (wanted.year) {
        int off = candidate.year ? std::abs(*wanted.year - *candidate.year) : 2;
        if (off > 1) {
            return std::nullopt;
        }
        score += off == 0 ? SAME_YEAR : NEAR_YEAR;
    }
    return score;
}

std::vector<Scoring::Match> Scoring::rank(const MovieTitle &wanted, const std::vector<FoundMovie> &candidates) const {
    std::vector<Match> matches;
    for (const FoundMovie &candidate : candidates) {
        std::optional<int> score = this->score(wanted, candidate);
        if (!score) {
            continue;
        }
        auto known = std::find_if(matches.begin(), matches.end(),
                                  [&](const Match &match) { return match.candidate.id == candidate.id; });
        if (known == matches.end()) {
            matches.push_back({candidate, *score});
        } else if (known->score < *score) {
            *known = {candidate, *score};
        }
    }
    std::stable_sort(matches.begin(), matches.end(), [](const Match &a, const Match &b) { return a.score > b.score; });
    return matches;
}

std::optional<Scoring::Match> Scoring::select(const MovieTitle &wanted, const std::vector<FoundMovie> &candidates) const {
    std::vector<Match> ranked = rank(wanted, candidates);
    if (!wanted.year) {
        bool isOnly = !ranked.empty() && ranked[0].score >= EXACT_TITLE
                && (ranked.size() == 1 || ranked[1].score < EXACT_TITLE);
        return acceptsWithoutYear && isOnly ? std::optional(ranked[0]) : std::nullopt;
    }
    if (ranked.empty() || ranked[0].score < minScore
            || (ranked.size() > 1 && ranked[1].score >= ranked[0].score - MARGIN)) {
        return std::nullopt;
    }
    return ranked[0];
}

// ---- the sources ----

MovieSource omdbSource(const std::string &key, Fetcher fetch) {
    return {"omdb", [key, fetch](const MovieTitle &wanted) {
        std::string url = std::string("https://") + OMDB + "/?apikey=" + formEncode(key) + "&type=movie&s="
                + formEncode(wanted.title) + (wanted.year ? "&y=" + std::to_string(*wanted.year) : "");
        Json json = parseObject(fetch(url, ""), OMDB);
        std::vector<FoundMovie> found;
        if (isOmdbError(json)) {
            return found;
        }
        for (const Json &movie : json.at("Search").items()) {
            FoundMovie candidate{valueIn(movie, "imdbID"), valueIn(movie, "Title"), yearIn(valueIn(movie, "Year")),
                    equalsIgnoreCase(valueIn(movie, "Type"), "movie") ? FoundMovie::Movie : FoundMovie::Other};
            if (isImdbId(candidate.id)) {
                found.push_back(candidate);
            }
        }
        return found;
    }};
}

MovieSource tmdbSource(const std::string &key, Fetcher fetch) {
    bool isToken = key.starts_with("eyJ"); // the read access token of version 4
    std::string authorization = isToken ? "Bearer " + key : "", parameter = isToken ? "" : "&api_key=" + formEncode(key);
    std::string base = std::string("https://") + TMDB + "/3/";
    return {"tmdb", [=](const MovieTitle &wanted) {
        std::string url = base + "search/movie?include_adult=false&language=en-US&query=" + formEncode(wanted.title)
                + (wanted.year ? "&year=" + std::to_string(*wanted.year) : "") + parameter;
        std::vector<FoundMovie> found;
        const Json json = parseObject(fetch(url, authorization), TMDB);
        for (const Json &movie : json.at("results").items()) {
            std::string id = valueIn(movie, "id"), title = valueIn(movie, "title");
            std::string original = valueIn(movie, "original_title");
            if (!isDigits(id) || id == "0") {
                continue;
            }
            for (const std::string &one : {title, original == title ? "" : original}) {
                if (!one.empty()) {
                    found.push_back({id, one, yearIn(valueIn(movie, "release_date"))});
                }
            }
        }
        return found;
    }, [=](const FoundMovie &candidate) {
        std::string url = base + "movie/" + candidate.id + "/external_ids" + (isToken ? "" : "?" + parameter.substr(1));
        return valueIn(parseObject(fetch(url, authorization), TMDB), "imdb_id");
    }};
}

MovieSource suggestSource(Fetcher fetch) {
    return {"suggest", [fetch](const MovieTitle &wanted) {
        std::string query = lowerCase(wanted.title + (wanted.year ? " " + std::to_string(*wanted.year) : ""));
        std::string url = std::string("https://") + SUGGEST + "/suggestion/x/" + replaced(formEncode(query), "+", "%20")
                + ".json";
        std::vector<FoundMovie> found;
        const Json json = parseObject(fetch(url, ""), SUGGEST);
        for (const Json &movie : json.at("d").items()) {
            std::string type = valueIn(movie, "qid");
            FoundMovie candidate{valueIn(movie, "id"), valueIn(movie, "l"), yearIn(valueIn(movie, "y")),
                    type == "movie" ? FoundMovie::Movie : type == "tvMovie" ? FoundMovie::TvMovie : FoundMovie::Other};
            if (isImdbId(candidate.id)) {
                found.push_back(candidate);
            }
        }
        return found;
    }};
}

// ---- searches ----

MovieSearch::Outcome MovieSearch::byRelease(const std::string &name) {
    std::optional<MovieTitle> wanted = _parser.parse(name);
    return wanted ? search(*wanted, false) : Outcome();
}

MovieSearch::Outcome MovieSearch::byTitle(const std::string &text) {
    std::vector<std::string> words = wordsIn(text, " \t");
    MovieTitle all{join(words, " "), std::nullopt}, wanted = all;
    if (!hasLetterOrDigit(all.title)) {
        return {};
    }
    if (const std::string last = words.back(); words.size() > 1 && last.size() == 4 && isDigits(last)
            && (last.starts_with("19") || last.starts_with("20"))) {
        words.pop_back();
        wanted = {join(words, " "), std::stoi(last)};
    }
    Outcome outcome = search(wanted, true);
    return outcome.status == Outcome::NotFound && wanted.year ? search(all, true) : outcome; // "Blade Runner 2049"
}

MovieSearch::Outcome MovieSearch::search(const MovieTitle &wanted, bool isTyped) {
    std::string key = normalizedTitle(wanted.title) + "|" + (wanted.year ? std::to_string(*wanted.year) : "")
            + (isTyped ? "|typed" : "");
    std::optional<Hit> hit;
    if (!_cache.get(key, hit)) {
        if (!_limit->allows()) {
            return {Outcome::Busy};
        }
        try {
            std::vector<FoundMovie> candidates = _source.search(wanted);
            std::optional<Scoring::Match> match;
            if (isTyped && !wanted.year) { // the first one with this title
                std::vector<Scoring::Match> ranked = _scoring.rank(wanted, candidates);
                match = !ranked.empty() && ranked[0].score >= Scoring::EXACT_TITLE ? std::optional(ranked[0]) : match;
            } else {
                match = _scoring.select(wanted, candidates);
            }
            std::string id = match ? _source.imdbId(match->candidate) : "";
            hit = isImdbId(id) ? std::optional(Hit{id, match->score}) : hit;
            logDebug(_source.name + " found " + std::to_string(candidates.size()) + " movies for " + key + ", "
                     + (hit ? "it is " + id : "none of them is it"));
        } catch (const std::runtime_error &e) {
            logWarn("Searching for a movie failed: " + std::string(e.what()));
        }
        _cache.put(key, hit);
    }
    return hit ? Outcome{Outcome::Found, hit->id, hit->score} : Outcome();
}

// ---- about one movie ----

namespace {

std::optional<int> numberIn(const std::string &text) { // "142 min", "1,234"
    std::string digits;
    for (char c : text) {
        if (isdigit(uint8_t(c))) {
            digits += c;
        } else if (c != ',' && c != '.' && c != ' ') {
            break;
        }
    }
    return digits.empty() || digits.size() > 9 ? std::nullopt : std::optional(std::stoi(digits));
}

std::optional<int> ratingIn(const std::string &text) { // "7.8", "8"
    size_t dot = text.find('.');
    std::string whole = text.substr(0, dot), tenth = dot == std::string::npos ? "0" : text.substr(dot + 1);
    if (!isDigits(whole) || whole.size() > 2 || !isDigits(tenth) || tenth.size() != 1) {
        return std::nullopt;
    }
    return std::stoi(whole) * 10 + std::stoi(tenth);
}

} // namespace

Movie OmdbDetails::movieFrom(const Json &json) {
    auto text = [&](const char *name) {
        std::string value = trim(valueIn(json, name));
        return equalsIgnoreCase(value, "N/A") ? "" : value;
    };
    auto plain = [&](const char *name) {
        std::string value = trim(withoutAccents(replaced(text(name), "\n", " ")));
        return value.empty() ? UNKNOWN : value;
    };
    auto list = [&](const char *name) {
        std::vector<std::string> items = split(plain(name), ',');
        std::transform(items.begin(), items.end(), items.begin(), [](const std::string &item) { return trim(item); });
        return join(items, "|");
    };
    Movie movie;
    movie.title = plain("Title");
    movie.language = list("Language");
    movie.country = list("Country");
    movie.director = list("Director");
    movie.genres = list("Genre");
    movie.plot = plain("Plot");
    movie.year = yearIn(text("Year"));
    movie.rating = ratingIn(text("imdbRating"));
    movie.votes = numberIn(text("imdbVotes"));
    movie.runtime = numberIn(text("Runtime"));
    return movie;
}

std::optional<Movie> OmdbDetails::get(const std::string &id, bool &isBusy) {
    std::optional<Movie> movie;
    if (!isImdbId(id) || _cache.get(id, movie)) {
        return movie;
    }
    if (!_limit->allows()) {
        logDebug("No details of " + id + ", OMDb was asked too often in the last minute");
        isBusy = true;
        return movie;
    }
    try {
        Json json = parseObject(_fetch(std::string("https://") + OMDB + "/?apikey=" + formEncode(_key) + "&i=" + id
                                       + "&plot=short", ""), OMDB);
        if (!isOmdbError(json) && equalsIgnoreCase(valueIn(json, "Type"), "movie")) {
            movie = movieFrom(json);
        }
        _cache.put(id, movie);
    } catch (const std::runtime_error &e) {
        logWarn("No details of " + id + ": " + e.what());
    }
    return movie;
}

std::optional<Movie> movieFromPage(const std::string &html) {
    if (html.find("<meta property=\"og:type\" content=\"video.movie\"/>") == std::string::npos) {
        return std::nullopt;
    }
    auto raw = [&](const std::string &start, const std::string &end) {
        size_t from = html.find(start), to = from == std::string::npos ? from : html.find(end, from + start.size());
        return to == std::string::npos ? "" : html.substr(from + start.size(), to - from - start.size());
    };
    auto label = [](const std::string &name) {
        return "<span class=\"ipc-metadata-list-item__label ipc-btn--not-interactable\" aria-disabled=\"false\">" + name
                + "</span>";
    };
    auto known = [](const std::string &text) { return text.empty() ? UNKNOWN : text; };
    auto list = [&](const std::string &name) { // the items follow each other without anything between them
        std::string items;
        for (char c : textOfHtml(raw(label(name), "</ul>"))) {
            bool isNext = c >= 'A' && c <= 'Z' && !items.empty() && items.back() != '-' && items.back() != ' ';
            items += (isNext ? "|" : "") + std::string(1, c);
        }
        return items;
    };
    Movie movie;
    movie.title = known(textOfHtml(raw("<meta property=\"og:title\" content=\"", "(")));
    std::string languages = list("Languages");
    movie.language = known(languages.empty() ? list("Language") : languages);
    movie.genres = known(list("Genres"));
    static const Pattern GAP("\\s{2,}"), COMMA("\\s+,\\s+");
    std::string countries = textOfHtml(raw(label("Countries of origin"), "</a>"));
    movie.country = known(GAP.replaceAll(countries.empty() ? textOfHtml(raw(label("Country of origin"), "</a>"))
                                                           : countries, "|"));
    movie.director = known(COMMA.replaceAll(textOfHtml(raw(" name-credits--crew-content\">", "</a>")), "|"));
    movie.plot = known(textOfHtml(raw("<ul class=\"ipc-metadata-list ipc-metadata-list--dividers-between "
            "ipc-metadata-list--compact ipc-metadata-list--base\" role=\"presentation\">", "</span>")));
    movie.year = yearIn(textOfHtml(raw(
            "<span class=\"hero__primary-text-suffix\" data-testid=\"hero__primary-text-suffix\">(", ")</span>")));
    movie.rating = ratingIn(textOfHtml(raw("<span class=\"ipc-rating-star--rating\">", "</span>")));
    static const Pattern VOTES("[\\s(]*(\\d+)(?:\\.(\\d))?([KM]?)[\\s)]*"), RUNTIME(".*\\((\\d{1,5}) min\\).*");
    if (auto votes = VOTES.groups(textOfHtml(raw("<span class=\"ipc-rating-star--voteCount\">", "</span>")));
            votes && (*votes)[1].size() < 5) { // 1.2M
        int unit = (*votes)[3] == "M" ? 1000000 : (*votes)[3] == "K" ? 1000 : 1;
        int64_t number = int64_t(std::stoi((*votes)[1])) * unit + ((*votes)[2].empty() ? 0 : std::stoi((*votes)[2])) * unit / 10;
        movie.votes = int(std::min<int64_t>(number, INT32_MAX));
    }
    if (auto runtime = RUNTIME.groups(textOfHtml(raw(label("Runtime"), "</li>")))) {
        movie.runtime = std::stoi((*runtime)[1]);
    }
    return movie;
}

} // namespace drftpd
