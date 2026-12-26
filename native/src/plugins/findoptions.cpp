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

#include "find.h"

#include "text.h"

#include <limits>
#include <sstream>

/** The options of SITE FIND, which tell what to look for. */
namespace drftpd {

namespace {

using Words = Find::Words;
using Query = Find::Query;
using BadArgument = Find::BadArgument;

/** Whether text has the form of the pattern, in which * is any text and ? any character. */
bool isLike(std::string_view pattern, std::string_view text) {
    size_t p = 0, t = 0, star = std::string::npos, resume = 0;
    while (t < text.size()) {
        if (p < pattern.size() && pattern[p] == '*') {
            star = ++p;
            resume = t;
        } else if (p < pattern.size() && pattern[p] == '?') {
            ++p;
            nextCodePoint(text, t);
        } else if (p < pattern.size() && pattern[p] == text[t]) {
            ++p;
            ++t;
        } else if (star != std::string::npos) { // the last * takes one more
            p = star;
            nextCodePoint(text, resume);
            t = resume;
        } else {
            return false;
        }
    }
    return pattern.find_first_not_of('*', p) == std::string::npos;
}

bool isLetterOrDigit(uint32_t c) {
    if (c < 0x80) {
        return isalnum(int(c)) != 0;
    }
    return !(c < 0xC0 && c != 0xAA && c != 0xB5 && c != 0xBA) && c != 0xD7 && c != 0xF7 && !(c >= 0x2000 && c < 0x2070)
            && !(c >= 0x3000 && c < 0x3004);
}

/** In lower case, without what is between them. */
std::vector<std::string> wordsOf(const std::string &text) {
    std::vector<std::string> words;
    bool isInWord = false;
    for (size_t pos = 0; pos < text.size();) {
        uint32_t c = nextCodePoint(text, pos);
        bool isPart = isLetterOrDigit(c) || c == '*' || c == '?';
        if (isPart && !isInWord) {
            words.emplace_back();
        }
        if (isPart) {
            appendUtf8(words.back(), c);
        }
        isInWord = isPart;
    }
    for (std::string &word : words) {
        word = lowerCase(word);
    }
    return words;
}

void checkWildcards(const std::string &text) {
    for (char c : {'*', '?'}) {
        size_t first = text.find(c);
        if (first >= 1 && first <= 3) {
            throw PatternError("Wildcards in the first three chars not allowed.");
        }
    }
}

int64_t numberOf(const std::string &text) {
    try {
        return parseLong(text);
    } catch (const std::invalid_argument &) {
        throw BadArgument("Invalid number: " + text);
    }
}

/** yyyy.MM.dd or yyyy.MM.dd.HH.mm.ss, in milliseconds. */
int64_t timeOf(const std::string &text) {
    tm time{}, given{};
    int length = 0;
    bool isValid = (text.size() == 10 && sscanf(text.c_str(), "%4d.%2d.%2d%n", &time.tm_year, &time.tm_mon,
                                                &time.tm_mday, &length) == 3)
            || (text.size() == 19 && sscanf(text.c_str(), "%4d.%2d.%2d.%2d.%2d.%2d%n", &time.tm_year, &time.tm_mon,
                                            &time.tm_mday, &time.tm_hour, &time.tm_min, &time.tm_sec, &length) == 6);
    time.tm_year -= 1900;
    time.tm_mon -= 1;
    time.tm_isdst = -1;
    given = time;
    time_t seconds = isValid ? mktime(&time) : 0;
    if (!isValid || size_t(length) != text.size() || time.tm_mday != given.tm_mday || time.tm_mon != given.tm_mon
            || time.tm_min != given.tm_min || time.tm_sec != given.tm_sec) {
        throw BadArgument("Invalid date: " + text + ", valid are yyyy.MM.dd and yyyy.MM.dd.HH.mm.ss");
    }
    return int64_t(seconds) * 1000;
}

bool isIn(const Find::Range &range, int64_t number) {
    return number >= range.first && number <= range.second;
}

} // namespace

std::function<bool(const std::string &)> Find::wordsIn(const std::string &text) {
    return [wanted = wordsOf(text)](const std::string &other) {
        std::vector<std::string> words = wordsOf(other);
        return !wanted.empty() && std::all_of(wanted.begin(), wanted.end(), [&](const std::string &pattern) {
            return std::any_of(words.begin(), words.end(),
                               [&](const std::string &word) { return isLike(pattern, word); });
        });
    };
}

Find::Range Find::rangeOf(const std::string &text, const std::function<int64_t(const std::string &)> &parse,
                          int64_t least) {
    size_t colon = text.find(':');
    std::string from = text.substr(0, colon), to = colon == std::string::npos ? from : text.substr(colon + 1);
    Range range{from.empty() ? least : parse(from), to.empty() ? std::numeric_limits<int64_t>::max() : parse(to)};
    if (range.first > range.second) {
        throw BadArgument("Range invalid, min value higher than max");
    }
    return range;
}

Find::Range Find::numbersOf(const std::string &text) {
    return rangeOf(text, numberOf, 0);
}

void Find::addOptions() {
    auto where = [](auto makeCondition) {
        return [makeCondition](Query &query, const Words &words) {
            query.conditions.push_back(makeCondition(join(words, " ")));
        };
    };
    using Condition = std::function<bool(const Entry &)>;

    add("name", {"<word[ word ..]> # The word(s) to search for", true, where([](const std::string &text) -> Condition {
        checkWildcards(text);
        return [isMatch = wordsIn(text)](const Entry &entry) { return isMatch(entry.name); };
    })});
    add("exact", {"<name> # Results need to include this exact name(s)", true, [](Query &query, const Words &words) {
        std::string name = join(words, " ");
        checkWildcards(name);
        if (name.find_first_of("*?") == std::string::npos) {
            query.name = name;
        }
        query.conditions.push_back([name](const Entry &entry) { return isLike(name, entry.name); });
    }});
    add("endswith", {"<name> # Results need to end with these name(s)", true, where([](const std::string &end) -> Condition {
        return [end](const Entry &entry) { return entry.name.ends_with(end); };
    })});
    add("regex", {"<pattern> # The pattern you would like to search for", true, where([](const std::string &regex) -> Condition {
        return [pattern = Pattern(regex)](const Entry &entry) {
            return pattern.matches(entry.isDirectory() ? entry.path + "/" : entry.path);
        };
    })});
    add("user", {"<user> # Search for entries that are owned by this user", true, where([](const std::string &name) -> Condition {
        return [name](const Entry &entry) { return entry.user == name; };
    })});
    add("group", {"<group> # Search for entries that have this group attached to it", true,
                  where([](const std::string &name) -> Condition {
        return [name](const Entry &entry) { return entry.group == name; };
    })});
    add("age", {"<start date>:<end date> # Valid date formats: <yyyy.MM.dd.HH.mm.ss> or <yyyy.MM.dd>", true,
                where([](const std::string &text) -> Condition {
        return [range = rangeOf(text, timeOf, std::numeric_limits<int64_t>::min())](const Entry &entry) {
            return isIn(range, entry.lastModified);
        };
    })});
    add("size", {"<min size>:<max size> # Search for entries that fall between min size and max size", true,
                 where([](const std::string &text) -> Condition {
        auto parse = [](const std::string &size) {
            try {
                return parseBytes(size);
            } catch (const std::invalid_argument &) {
                throw BadArgument("Invalid size in -size option: " + size);
            }
        };
        return [range = rangeOf(text, parse, 0)](const Entry &entry) { return isIn(range, entry.size); };
    })});
    add("0byte", {"Search for 0byte files", false, where([](const std::string &) -> Condition {
        return [](const Entry &entry) { return entry.size == 0; };
    })});

    auto type = [](Entry::Type type) {
        return [type](Query &query, const Words &) { query.type = type; };
    };
    for (const char *name : {"file", "f"}) {
        add(name, {"Search for files", false, [name](Query &query, const Words &) {
            query.type = Entry::File;
            query.filesOnly = std::string("-") + name;
        }});
    }
    add("dir", {"Search for directories", false, type(Entry::Directory)});
    add("d", {"Search for directories", false, type(Entry::Directory)});
    add("slaves", {"<slave[ slave ..]> # Slave(s) to include in the search", true, [](Query &query, const Words &words) {
        query.filesOnly = "-slaves";
        query.conditions.push_back([isMatch = wordsIn(join(words, " "))](const Entry &entry) {
            return !entry.slaves.empty() && isMatch(join(entry.slaves, " "));
        });
    }});
    add("nbrofslaves", {"<min>:<max> # The found entries need to have at least min slaves holding the files and max slaves",
                        true, [](Query &query, const Words &words) {
        query.filesOnly = "-nbrofslaves";
        query.conditions.push_back([range = numbersOf(words[0])](const Entry &entry) {
            return isIn(range, int64_t(entry.slaves.size()));
        });
    }});

    add("section", {"<Section name> # Search only in specified section", true, [this](Query &query, const Words &words) {
        std::optional<Section> section = _master.sections()->named(words[0], _master.vfs);
        if (!section) {
            throw BadArgument("Unknown section: " + words[0]);
        }
        query.start = section->path;
    }});
    add("limit", {"<amount> # The amount of items that should be shown", true, [](Query &query, const Words &words) {
        int64_t limit = numberOf(words[0]);
        query.limit = limit > 0 && limit < query.mostResults ? int(limit) : query.mostResults;
    }});
    add("sort", {"<field> [asc|desc] # Sort on field either ascending or descending", true,
                 [](Query &query, const Words &words) {
        query.sortField = lowerCase(words[0]);
        if (words.size() == 2) {
            query.order = lowerCase(words[1]) == "desc" ? Query::Descending : Query::Ascending;
        }
    }});
    add("random", {"No sorting order, first come first serve", false,
                   [](Query &query, const Words &) { query.order = Query::Random; }});
    add("quiet", {"Do not output found items", false, [](Query &query, const Words &) { query.isQuiet = true; }});
    add("dupe", {"[oldest|newest] # Only dirs whose name exists more than once, actions run on all copies but the kept one "
                 "(default keeps the oldest = first created)", false, [](Query &query, const Words &words) {
        std::string kept = words.empty() ? "oldest" : lowerCase(join(words, " "));
        if (kept != "oldest" && kept != "newest") {
            throw BadArgument("Invalid argument for -dupe option, expected oldest or newest");
        }
        query.dupes = kept == "oldest" ? Query::KeepOldest : Query::KeepNewest;
        query.type = Entry::Directory;
    }});

    auto releases = [this](auto numberOfStatus) {
        return [this, numberOfStatus](Query &query, const Words &words) {
            query.type = Entry::Directory;
            Range range = words.empty() ? Range(1, std::numeric_limits<int64_t>::max()) : numbersOf(words[0]);
            query.conditions.push_back([this, numberOfStatus, range](const Entry &entry) {
                try {
                    std::optional<ReleaseStatus> status = _releases.knownStatus(entry.path);
                    return status && isIn(range, numberOfStatus(*status));
                } catch (const VfsError &) {
                    return false;
                }
            });
        };
    };
    auto missing = [](const ReleaseStatus &status) { return status.missing(); };
    add("incomplete", {"Find incomplete zipscript enabled releases", false, [use = releases(missing)](Query &query, const Words &) {
        use(query, {});
    }});
    add("present", {"<min files>:<max files> # Find zipscript enabled releases that have between min and max files uploaded",
                    true, releases([](const ReleaseStatus &status) { return status.present; })});
    add("missing", {"<min files>:<max files> # Find zipscript enabled releases that have between min and max files missing",
                    true, releases(missing)});
    add("percent", {"<min percentage>:<max percentage> # Find zipscript enabled releases that are between min and max "
                    "percentage complete", true,
                    releases([](const ReleaseStatus &status) { return percentOf(status.present, status.total); })});
    addAudioOptions(Audio::Mp3, "mp3");
    addAudioOptions(Audio::Flac, "flac");
}

void Find::addAudioOptions(Audio kind, const std::string &prefix) {
    using IsMatch = std::function<bool(const AudioInfo &)>;
    auto addOne = [&](const std::string &name, const std::string &help, std::function<IsMatch(const std::string &)> make) {
        add(prefix + name, {help, true, [this, kind, make](Query &query, const Words &words) {
            query.conditions.push_back([this, kind, isMatch = make(join(words, " "))](const Entry &entry) {
                try {
                    std::optional<AudioInfo> info = _releases.knownAudio(kind, entry.path);
                    return info && info->hasTag && isMatch(*info);
                } catch (const VfsError &) {
                    return false;
                }
            });
        }});
    };
    const std::string releases = "Search " + std::string(kind == Audio::Mp3 ? "Mp3" : "Flac") + " releases that ";
    for (auto &[name, field] : std::initializer_list<std::pair<const char *, std::string AudioInfo::*>>{
             {"genre", &AudioInfo::genre}, {"title", &AudioInfo::title}, {"artist", &AudioInfo::artist},
             {"album", &AudioInfo::album}}) {
        addOne(name, "<name> # " + releases + "has the supplied " + name, [field = field](const std::string &text) -> IsMatch {
            return [field, isMatch = wordsIn(text)](const AudioInfo &info) { return isMatch(info.*field); };
        });
    }
    addOne("year", "<min year>:<max year> # " + releases + "fall within min and max year", [](const std::string &text) -> IsMatch {
        return [range = rangeOf(text, numberOf, 1)](const AudioInfo &info) {
            bool isNumber = !info.year.empty() && info.year.size() < 10
                    && info.year.find_first_not_of("0123456789") == std::string::npos;
            return isNumber && isIn(range, std::stoi(info.year));
        };
    });
}

} // namespace drftpd
