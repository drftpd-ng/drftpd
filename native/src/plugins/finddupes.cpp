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

#include "nukes.h"
#include "session.h"
#include "text.h"

#include <limits>

/** SITE FIND -dupe: releases that are there more than once. */
namespace drftpd {

namespace {

constexpr int64_t TOO_LARGE = std::numeric_limits<int64_t>::max();
constexpr int DEEPEST = 4, MOST_ENTRIES = 10000;

std::string dateText(int64_t millis) {
    time_t seconds = time_t(millis / 1000);
    tm local{};
    localtime_r(&seconds, &local);
    char text[32];
    strftime(text, sizeof text, "%Y.%m.%d %H:%M:%S", &local);
    return text;
}

} // namespace

/** Those that are directly in a section, or in one of its directories for a date. */
std::vector<Entry> Find::releasesOf(const std::vector<Entry> &directories) const {
    std::vector<Entry> releases;
    std::set<std::string> paths, nested;
    std::map<std::string, std::set<std::string>> dates; // of the dated sections
    auto sections = _master.sections();
    for (const Entry &entry : directories) {
        std::optional<Section> section = sections->of(entry.path);
        std::string parent = parentOf(entry.path);
        if (!section || section->path == "/" || Nukes::withoutPrefix(entry.path) != entry.path) {
            continue;
        }
        if (section->isDated) {
            if (!parent.starts_with(section->path + "/")) {
                continue;
            }
            auto it = dates.find(section->name);
            if (it == dates.end()) {
                it = dates.emplace(section->name, sections->dates(*section)).first;
            }
            if (!it->second.count(parent.substr(section->path.size() + 1))) {
                continue;
            }
        } else if (parent != section->path) {
            continue;
        }
        releases.push_back(entry);
        paths.insert(entry.path);
    }
    // One that is in another one, as sections can be: neither is touched
    for (const std::string &path : paths) {
        for (std::string above = parentOf(path); above != "/"; above = parentOf(above)) {
            if (paths.count(above)) {
                nested.insert({path, above});
            }
        }
    }
    std::erase_if(releases, [&](const Entry &entry) { return nested.count(entry.path) != 0; });
    return releases;
}

std::vector<Find::Group> Find::groupsOf(const std::vector<Entry> &releases, const Query &query,
                                        const std::optional<Pattern> &exclude) const {
    std::map<std::string, std::vector<Copy>> byName;
    for (const Entry &entry : releases) {
        if (!exclude || !exclude->find(entry.name)) {
            byName[lowerCase(entry.name)].push_back({entry.path, entry.name,
                    entry.created > 0 ? entry.created : entry.lastModified, entry.lastModified});
        }
    }
    std::vector<Group> groups;
    for (auto &[name, copies] : byName) {
        if (copies.size() > 1) {
            std::sort(copies.begin(), copies.end(), [](const Copy &a, const Copy &b) {
                return a.created != b.created ? a.created < b.created : a.path < b.path;
            });
            size_t kept = query.dupes == Query::KeepNewest ? copies.size() - 1 : 0;
            groups.push_back({std::move(copies), kept});
        }
    }
    return groups;
}

std::optional<int64_t> Find::lastChange(const std::string &path) const {
    std::optional<Entry> release = _master.vfs.find(path);
    if (!release) {
        return std::nullopt;
    }
    int64_t last = release->lastModified;
    int entries = 0;
    std::vector<std::string> level{path};
    for (int depth = 0; !level.empty(); depth++) {
        std::vector<std::string> below;
        for (const std::string &directory : level) {
            std::vector<Entry> content;
            try {
                content = _master.vfs.list(directory);
            } catch (const VfsError &) { // deleted meanwhile
            }
            for (const Entry &entry : content) {
                if (++entries > MOST_ENTRIES || (entry.isDirectory() && depth == DEEPEST)) {
                    return TOO_LARGE;
                }
                last = std::max(last, entry.lastModified);
                if (entry.isDirectory()) {
                    below.push_back(entry.path);
                }
            }
        }
        level = std::move(below);
    }
    return last;
}

Reply Find::findDupes(Call &call, const Query &query, const std::vector<Action> &actions,
                      const std::vector<Entry> &entries) {
    std::string excluded = trim(call.setting("dupe.exclude", ""));
    if (excluded.empty()) {
        excluded = "^((cd|dvd|disc|disk)[0-9]+|sample|samples|subs|proof|covers?|extras?)$";
    }
    std::optional<Pattern> exclude;
    int64_t minAge = 60 * 60000;
    try {
        if (lowerCase(excluded) != "none") {
            exclude = Pattern(excluded, true);
        }
        std::string minutes = trim(call.setting("dupe.min.age", ""));
        if (!minutes.empty()) {
            minAge = parseLong(minutes) * 60000;
        }
    } catch (const PatternError &e) {
        return {500, std::string("Invalid dupe.exclude pattern: ") + e.what()};
    } catch (const std::invalid_argument &) {
        minAge = -1;
    }
    if (minAge < 0) {
        return {500, "Invalid find.conf: dupe.min.age must be a number of minutes: " + call.setting("dupe.min.age", "")};
    }
    const int64_t now = nowMillis();
    auto isActive = [&](int64_t changed) { return minAge > 0 && now - changed < minAge; };

    Reply reply(200, actions.empty() ? "Find complete! Dry run, nothing was changed." : "Find complete!");
    std::set<std::string> touched;
    int results = 0;
    for (Group &group : groupsOf(releasesOf(entries), query, exclude)) {
        if (results == query.limit) {
            break;
        }
        ++results;
        for (Copy &copy : group.copies) {
            copy.changed = std::max(copy.changed, lastChange(copy.path).value_or(copy.changed));
        }
        const Copy &kept = group.copies[group.kept];
        auto problemOf = [&](const Copy &copy) -> std::string {
            return copy.changed == TOO_LARGE   ? "SKIP (too large to check)"
                    : isActive(copy.changed)   ? "SKIP (active)"
                    : kept.changed == TOO_LARGE ? "SKIP (kept copy too large to check)"
                    : isActive(kept.changed)   ? "SKIP (kept copy active)"
                                               : "";
        };
        if (!query.isQuiet) {
            reply.add("Dupe " + kept.name + " (" + std::to_string(group.copies.size()) + " copies):");
            for (const Copy &copy : group.copies) {
                std::string problem = &copy == &kept ? "KEEP" : problemOf(copy);
                reply.add("  " + (problem.empty() ? "DUPE" : problem) + " " + copy.path + " (created "
                          + dateText(copy.created) + ")");
            }
        }
        for (const Copy &copy : group.copies) {
            if (actions.empty() || &copy == &kept || !problemOf(copy).empty()) {
                continue;
            }
            // Look again: a user may have changed something since then, and an action too
            std::optional<int64_t> keptChange = lastChange(kept.path), change = lastChange(copy.path);
            std::string whyNot = touched.count(kept.path) ? " was acted on in this run"
                    : !keptChange                         ? " no longer exists"
                    : *keptChange == TOO_LARGE            ? " is too large to check"
                    : isActive(*keptChange)               ? " was modified recently"
                                                          : "";
            if (!whyNot.empty()) {
                reply.add("  SKIP group " + kept.name + ": kept copy " + kept.path + whyNot);
                break;
            }
            if (!change) {
                reply.add("    SKIP " + copy.path + ": no longer exists");
                continue;
            }
            if (*change == TOO_LARGE || isActive(*change)) {
                reply.add(std::string("    SKIP (") + (*change == TOO_LARGE ? "too large to check" : "active") + ") "
                          + copy.path);
                continue;
            }
            touched.insert(copy.path);
            for (const Action &action : actions) {
                std::optional<Entry> entry = _master.vfs.find(copy.path);
                std::vector<Nuke> nukes = _master.nukes.all();
                if (!entry) {
                    break; // by the action before
                }
                if (action.name == "nuke" && std::any_of(nukes.begin(), nukes.end(), [&](const Nuke &nuke) {
                        return nameOf(nuke.path) == copy.name;
                    })) {
                    reply.add("    SKIP (name already nuked) " + copy.path);
                    continue;
                }
                Outcome outcome = action.run(call, *entry);
                if (!outcome.text.empty() && (!query.isQuiet || outcome.failed)) {
                    reply.add("    " + outcome.text);
                }
            }
        }
    }
    reply.lines.insert(reply.lines.begin(), results == 0 ? call.session.text("find.empty")
            : call.session.text("find.dupe.header", {{"limit", std::to_string(query.limit)},
                                                     {"results", std::to_string(results)}}));
    return reply;
}

} // namespace drftpd
