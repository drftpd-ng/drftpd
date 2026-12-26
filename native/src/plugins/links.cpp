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

#include "links.h"

#include "languages.h"

#include <algorithm>

namespace drftpd {

namespace {

constexpr size_t MAX_NAME = 255, MAX_VALUE = 200; // bytes

bool isBelow(const std::string &path, const std::string &directory) { // or the directory itself
    return directory == "/" || (path.starts_with(directory)
            && (path.size() == directory.size() || path[directory.size()] == '/'));
}

bool isNuked(const std::string &path) {
    return path.find("/" + Nukes::PREFIX) != std::string::npos;
}

std::string yearIn(const std::string &text) {
    auto isDigit = [&](size_t i) { return i < text.size() && text[i] >= '0' && text[i] <= '9'; };
    for (size_t start = 0; start < text.size(); start++) {
        size_t end = start;
        while (isDigit(end)) {
            end++;
        }
        if (end - start == 4) {
            return text.substr(start, 4);
        }
        start = std::max(start, end);
    }
    return "";
}

} // namespace

std::string directoryNameOf(const std::string &text) {
    auto isBetween = [](uint32_t c, uint32_t first, uint32_t last) { return c >= first && c <= last; };
    std::string name;
    for (size_t pos = 0; pos < text.size();) {
        uint32_t c = nextCodePoint(text, pos);
        if (c <= ' ' || isBetween(c, 0x7F, 0xA0) || isBetween(c, 0x2000, 0x200A) || c == 0x2028 || c == 0x2029
                || c == 0x202F || c == 0x205F || c == 0x3000) {
            c = ' ';
        } else if (c == 0xAD || c == 0xFEFF || isBetween(c, 0x200B, 0x200F) || isBetween(c, 0x202A, 0x202E)
                || isBetween(c, 0x2060, 0x206F) || isBetween(c, 0xE000, 0xF8FF)) {
            continue; // nothing to see
        } else if (c < 0x80 && std::string("/\\<>:\"|?*").find(char(c)) != std::string::npos) {
            c = '-';
        }
        if ((c == ' ' || c == '.') && !name.empty() && name.back() == char(c)) {
            continue;
        }
        std::string next;
        appendUtf8(next, c);
        if (name.size() + next.size() > MAX_VALUE) {
            break;
        }
        if (!name.empty() || (c != ' ' && c != '.' && c != '-')) {
            name += next;
        }
    }
    name.erase(name.find_last_not_of(" .-") + 1);
    // The files of the site may be on a disk of Windows
    std::string first = name.substr(0, name.find('.'));
    bool isReserved = equalsIgnoreCase(first, "CON") || equalsIgnoreCase(first, "PRN")
            || equalsIgnoreCase(first, "AUX") || equalsIgnoreCase(first, "NUL");
    if (first.size() == 4 && first[3] >= '1' && first[3] <= '9') {
        isReserved = equalsIgnoreCase(first.substr(0, 3), "COM") || equalsIgnoreCase(first.substr(0, 3), "LPT");
    }
    return isReserved ? name.insert(first.size(), "_") : name;
}

// ---- the configuration ----

void Links::load(Host &host) {
    reload();
    _master.vfs.whenChanged([this](const VfsEvent &event) {
        if (event.entry.isLink() || (event.type != VfsEvent::Deleted && event.type != VfsEvent::Renamed)) {
            return;
        }
        bool isRename = event.type == VfsEvent::Renamed;
        if (event.entry.isDirectory()) {
            add({isRename ? Task::Renamed : Task::Removed, event.entry.path, event.oldPath});
        }
        check(parentOf(event.entry.path));
        if (isRename) {
            check(parentOf(event.oldPath));
        }
    });
    host.listen([this](const plugin::Event &event) {
        if (event.type == plugin::Event::DirectoryCreated) {
            add({Task::Created, event.path, ""});
            check(event.path);
            check(parentOf(event.path));
        } else if (event.type == plugin::Event::Uploaded) {
            check(parentOf(event.path));
        }
    });
    _master.commands.after("STOR", 300, [this](Call &call, Reply &) { // now mediainfo has looked at it, too
        if (call.transfer) {
            check(parentOf(call.transfer->path));
        }
    });
    _master.commands.add("LinkManagerCommands.doSITE_FIXLINKS", [this](Call &call) {
        if (!call.argument.empty()) {
            throw ImproperUsage();
        }
        add({Task::Fix, call.session.directory(), ""});
        return replies::ok();
    });
    _worker = std::thread([this] { work(); });
}

void Links::unload() {
    {
        std::lock_guard lock(_mutex);
        _stopping = true;
    }
    _wake.notify_all();
    if (_worker.joinable()) {
        _worker.join();
    }
}

void Links::reload() {
    Properties config = Properties::loadConfig("plugins/links.conf");
    size_t count = 10;
    if (std::filesystem::exists(configPath("plugins/latestdir.conf"))) {
        count = size_t(std::max<int64_t>(0, parseLong(trim(
                Properties::loadConfig("plugins/latestdir.conf").get("maxcount", "10")))));
    }
    Rules rules;
    for (int i = 1; config.find(std::to_string(i) + ".type"); i++) {
        try {
            Rule rule = ruleFrom(config, std::to_string(i) + ".");
            rule.count = count;
            if (rule.type == Type::Sorted) {
                checkSorted(rule, rules);
            }
            rules.push_back(std::move(rule));
        } catch (const std::exception &e) {
            logError("links.conf: number " + std::to_string(i) + " is skipped: " + e.what());
        }
    }
    {
        std::lock_guard lock(_mutex);
        _rules = std::make_shared<const Rules>(std::move(rules));
    }
    add({Task::Reload, "", ""});
}

Links::Rule Links::ruleFrom(const Properties &config, const std::string &number) {
    auto text = [&](const char *key, const char *fallback) { return trim(config.get(number + key, fallback)); };
    const std::map<std::string, Type, IgnoreCaseLess> types{{"LatestDir", Type::LatestDir},
            {"NFOMissing", Type::NfoMissing}, {"NoSample", Type::NoSample}, {"SFVIncomplete", Type::SfvIncomplete},
            {"SFVMissing", Type::SfvMissing}, {"ZipIncomplete", Type::ZipIncomplete}, {"Sorted", Type::Sorted}};
    auto type = types.find(text("type", ""));
    if (type == types.end()) {
        throw std::runtime_error("there is no type " + text("type", ""));
    }
    Rule rule{type->second, text("dirname", "%"), text("linkname", ""), {}, Pattern(text("exclude", "")),
              Pattern(text("sectionexclude", "")), {}, false, false, {}, {}, {}, 0};
    if (rule.linkName.empty()) {
        throw std::runtime_error("it has no linkname");
    }
    for (const std::string &name : split(text("section", "*"), ',')) {
        if (trim(name) == "*") {
            rule.sections.clear();
            break;
        }
        if (!trim(name).empty()) {
            rule.sections.insert(trim(name));
        }
    }
    for (const std::string &item : split(text("deleteon", "*"), ';')) {
        std::string command = trim(item);
        bool isAll = command == "*";
        rule.deletes |= isAll || equalsIgnoreCase(command, "wipe") || equalsIgnoreCase(command, "rmd");
        rule.deletesNuked |= isAll || equalsIgnoreCase(command, "nuke");
    }
    if (rule.type == Type::Sorted) {
        makeSorted(rule, config, number);
        return rule;
    }
    if (std::string parts = text("addparentdir", ""); !parts.empty()) {
        rule.parts.emplace(parts);
    }
    if (rule.directory != "%") {
        rule.directory = resolvePath("/", rule.directory);
    }
    if (rule.type == Type::NoSample) {
        std::string sample = text("samplename", "");
        rule.sample.emplace(sample.empty() ? "(?i)sample" : sample);
    }
    return rule;
}

void Links::makeSorted(Rule &rule, const Properties &config, const std::string &number) {
    auto text = [&](const char *key, const char *fallback) { return trim(config.get(number + key, fallback)); };
    const std::map<std::string, SortBy, IgnoreCaseLess> values{
            {"genre", SortBy::Genre}, {"year", SortBy::Year}, {"artist", SortBy::Artist},
            {"language", SortBy::Language}};
    auto sortBy = values.find(text("sortby", ""));
    if (sortBy == values.end()) {
        throw std::runtime_error("sortby must be genre, year, artist or language");
    }
    rule.sortBy = sortBy->second;
    if (!rule.directory.starts_with("/") || resolvePath("/", rule.directory) == "/") {
        throw std::runtime_error("dirname must be a directory such as /SORTED/BY-GENRE");
    }
    rule.directory = resolvePath("/", rule.directory);
    std::string unknown = directoryNameOf(text("unknown", ""));
    rule.unknown = unknown.empty() ? "Unknown" : unknown;
    std::string parts = text("subdirs", "");
    rule.parts.emplace(parts.empty() ? "(?i)(sample|(cd|dvd|dis[ck])[0-9]+)" : parts);
}

void Links::checkSorted(const Rule &rule, const Rules &others) const {
    for (const Rule &other : others) {
        if (other.type == Type::Sorted && equalsIgnoreCase(other.directory, rule.directory)) {
            throw std::runtime_error("another one has the same dirname");
        }
    }
    auto sections = _master.sections();
    for (const std::string &name : rule.sections) {
        if (!sections->named(name, _master.vfs)) {
            logWarn("links.conf: there is no section " + name + " yet");
        }
    }
    for (const Section &section : sections->all(_master.vfs)) {
        // Without sections.conf the top directory of the links is a section, too
        bool isOwn = rule.sections.empty() && section.path == rule.directory.substr(0, rule.directory.find('/', 1));
        if (!isOwn && section.path != "/" && (rule.sections.empty() || rule.sections.count(section.name))
                && isBelow(lowerCase(rule.directory), lowerCase(section.path))) {
            throw std::runtime_error("dirname is in the section " + section.name + " that it is for");
        }
    }
}

// ---- the worker: it does what the events of the site ask for, and looks at the directories as they are then ----

void Links::add(Task task) {
    std::lock_guard lock(_mutex);
    _tasks.push_back(std::move(task));
    _wake.notify_all();
}

void Links::check(const std::string &directory) {
    std::lock_guard lock(_mutex);
    _toCheck.insert(directory);
    _wake.notify_all();
}

void Links::work() {
    std::unique_lock lock(_mutex);
    for (;;) {
        _wake.wait(lock, [this] { return _stopping || !_tasks.empty() || !_toCheck.empty(); });
        if (_stopping) {
            return;
        }
        std::shared_ptr<const Rules> rules = _rules;
        std::deque<Task> tasks;
        if (!_tasks.empty()) {
            tasks.push_back(std::move(_tasks.front()));
            _tasks.pop_front();
        }
        std::set<std::string> directories;
        if (_tasks.empty()) {
            directories.swap(_toCheck);
        }
        lock.unlock();
        for (const Task &task : tasks) {
            run(*rules, task);
        }
        for (const std::string &directory : directories) {
            for (const Rule &rule : *rules) {
                update(rule, directory);
            }
        }
        lock.lock();
    }
}

void Links::run(const Rules &rules, const Task &task) {
    if (task.type == Task::Reload) {
        _sortedLinks.clear();
        return;
    }
    if (task.type == Task::Fix) {
        try {
            for (const Entry &entry : _master.vfs.list(task.path)) {
                if (entry.isDirectory()) {
                    add({Task::Fix, entry.path, ""});
                }
            }
        } catch (const VfsError &) {
            return;
        }
    }
    for (const Rule &rule : rules) {
        try {
            if (task.type == Task::Created && rule.type == Type::LatestDir) {
                addLatest(rule, task.path);
            } else if (task.type == Task::Removed && rule.deletes) {
                removeLinks(rule, task.path);
            } else if (task.type == Task::Fix) {
                removeDangling(rule, task.path);
                update(rule, task.path);
            } else if (task.type == Task::Renamed) {
                std::map<std::string, int64_t> created; // of the links, by target
                if (rule.type == Type::LatestDir) {
                    for (const Entry &link : linksIn(linkDirectory(rule, task.oldPath))) {
                        created[link.target] = link.created;
                    }
                }
                for (const std::string &target : removeLinks(rule, task.oldPath)) {
                    std::string moved = task.path + target.substr(task.oldPath.size());
                    if (rule.type == Type::LatestDir) {
                        addLatest(rule, moved, created[target]);
                    } else {
                        update(rule, moved);
                    }
                }
                update(rule, task.path);
            }
        } catch (const VfsError &e) { // changed meanwhile
            logDebug("Links of " + task.path + ": " + e.what());
        }
    }
}

// ---- which links there shall be ----

std::optional<std::string> Links::sectionFor(const Rule &rule, const std::string &directory) const {
    std::string above = parentOf(directory);
    if (directory == "/" || above == "/" || rule.excluded.matches(directory)
            || (rule.deletesNuked && isNuked(directory))) {
        return std::nullopt;
    }
    std::optional<Section> section = _master.sections()->of(directory);
    if (!section || section->name.empty()) {
        if (!rule.sections.empty()) {
            return std::nullopt;
        }
        return directory.substr(1, directory.find('/', 1) - 1);
    }
    if (directory == section->path || (section->isDated && above == section->path)
            || rule.excludedSections.matches(section->name)
            || (!rule.sections.empty() && !rule.sections.count(section->name))) {
        return std::nullopt;
    }
    return section->name;
}

std::string Links::linkDirectory(const Rule &rule, const std::string &directory) {
    if (rule.directory != "%") {
        return rule.directory;
    }
    std::string above = parentOf(directory);
    return rule.isPart(nameOf(directory)) && above != "/" ? parentOf(above) : above;
}

std::string Links::linkPath(const Rule &rule, const std::string &directory, const std::string &section) const {
    std::string name = nameOf(directory);
    if (rule.isPart(name)) {
        name = nameOf(parentOf(directory)) + "-" + name;
    }
    std::string link = replaced(replaced(rule.linkName, "${dirname}", name), "${section}", section);
    return joinPath(linkDirectory(rule, directory), link);
}

std::optional<bool> Links::wantsLink(const Rule &rule, const std::string &directory) {
    const std::vector<Entry> content = _master.vfs.list(directory);
    auto hasFile = [&](const char *extension) {
        return std::any_of(content.begin(), content.end(), [&](const Entry &entry) {
            return entry.isFile() && hasExtension(entry.name, extension);
        });
    };
    auto hasDirectory = [&](const std::function<bool(const std::string &)> &isThis) {
        return std::any_of(content.begin(), content.end(),
                           [&](const Entry &entry) { return entry.isDirectory() && isThis(entry.name); });
    };
    auto isPart = [&](const std::string &name) { return rule.isPart(name); };
    try {
        switch (rule.type) {
            case Type::NfoMissing: // but not in directories that only hold releases
                return !hasFile(".nfo")
                        && (hasDirectory(isPart) || !hasDirectory([](const std::string &) { return true; }));
            case Type::SfvMissing:
                return !hasFile(".sfv") && !hasDirectory(isPart);
            case Type::NoSample: {
                auto isSample = [&](const std::string &name) { return rule.sample->matches(name); };
                return !isSample(nameOf(directory)) && !hasDirectory(isSample)
                        && std::any_of(content.begin(), content.end(), [](const Entry &e) { return e.isFile(); });
            }
            case Type::SfvIncomplete: {
                if (!hasFile(".sfv")) {
                    return false;
                }
                std::optional<Sfv> sfv = _releases.sfv(directory);
                return sfv && _releases.status(*sfv, directory).missing() > 0;
            }
            case Type::ZipIncomplete: {
                if (!hasFile(".zip")) {
                    return false;
                }
                std::optional<Diz> diz = _releases.diz(directory);
                return diz && _releases.status(*diz, directory).missing() > 0;
            }
            case Type::LatestDir: case Type::Sorted: break;
        }
    } catch (const SlaveUnavailable &) {
    } catch (const SlaveFailure &) {
    }
    return std::nullopt;
}

void Links::update(const Rule &rule, const std::string &directory) {
    if (rule.type == Type::LatestDir) {
        return;
    }
    try {
        std::optional<Entry> entry = _master.vfs.find(directory);
        if (!entry || !entry->isDirectory()) {
            return;
        }
        if (rule.type == Type::Sorted) {
            updateSorted(rule, releaseOf(rule, entry->path));
            return;
        }
        std::optional<std::string> section = sectionFor(rule, entry->path);
        if (!section) {
            return;
        }
        std::optional<bool> wanted = wantsLink(rule, entry->path);
        std::string path = linkPath(rule, entry->path, *section);
        if (!wanted) {
            return;
        }
        if (*wanted) {
            makeLink(path, entry->path);
            return;
        }
        std::optional<Entry> link = _master.vfs.find(path);
        if (link && link->isLink() && link->target == entry->path) {
            _master.vfs.remove(link->path);
        }
    } catch (const VfsError &e) { // changed meanwhile
        logDebug("Links of " + directory + ": " + e.what());
    } catch (const std::exception &e) {
        logError("Links of " + directory + ": " + e.what());
    }
}

// ---- links ----

std::vector<Entry> Links::linksIn(const std::string &directory) const {
    std::optional<Entry> entry = _master.vfs.find(directory);
    if (!entry || !entry->isDirectory()) {
        return {};
    }
    std::vector<Entry> links = _master.vfs.list(directory);
    std::erase_if(links, [](const Entry &link) { return !link.isLink(); });
    return links;
}

/** False when the name is taken by something else, or can not be used. */
bool Links::makeLink(const std::string &path, const std::string &target) {
    if (nameOf(path).size() > MAX_NAME) {
        logWarn("There is no link to " + target + ", its name would be too long");
        return false;
    }
    std::optional<Entry> old = _master.vfs.find(path);
    if (old && (!old->isLink() || old->target == target)) {
        return old->isLink();
    }
    if (old) {
        _master.vfs.remove(old->path);
    }
    _master.vfs.createDirectories(parentOf(path));
    _master.vfs.createLink(path, target, "drftpd", "drftpd");
    return true;
}

std::set<std::string> Links::removeLinks(const Rule &rule, const std::string &target) {
    std::set<std::string> targets;
    if (rule.type == Type::Sorted) {
        std::vector<std::string> links;
        for (const auto &[to, link] : sortedLinks(rule)) {
            if (isBelow(to, target)) {
                targets.insert(to);
                links.push_back(link);
            }
        }
        for (const std::string &link : links) {
            removeSorted(rule, link);
        }
        return targets;
    }
    for (const Entry &link : linksIn(linkDirectory(rule, target))) {
        if (isBelow(link.target, target)) {
            targets.insert(link.target);
            _master.vfs.remove(link.path);
        }
    }
    return targets;
}

void Links::removeDangling(const Rule &rule, const std::string &directory) {
    bool isOfLinks = rule.type == Type::Sorted ? parentOf(directory) == rule.directory : directory == rule.directory;
    if (!isOfLinks || !rule.deletes) {
        return;
    }
    for (const Entry &link : linksIn(directory)) {
        if (_master.vfs.find(link.target)) {
            continue;
        }
        if (rule.type == Type::Sorted) {
            removeSorted(rule, link.path);
        } else {
            _master.vfs.remove(link.path);
        }
    }
}

void Links::addLatest(const Rule &rule, const std::string &directory, int64_t created) {
    std::optional<std::string> section = sectionFor(rule, directory);
    if (!section || rule.excluded.matches(nameOf(directory)) || !_master.vfs.find(directory)) {
        return;
    }
    std::string path = linkPath(rule, directory, *section);
    if (!makeLink(path, directory)) {
        return;
    }
    if (created > 0) {
        _master.vfs.setCreated(path, created);
    }
    const std::string prefix = rule.linkName.substr(0, rule.linkName.find("${"));
    std::vector<Entry> links = linksIn(parentOf(path));
    std::erase_if(links, [&](const Entry &link) { return !link.name.starts_with(prefix); }); // of other rules
    std::stable_sort(links.begin(), links.end(), [](const Entry &a, const Entry &b) { return a.created < b.created; });
    for (size_t i = 0; i + rule.count < links.size(); i++) {
        _master.vfs.remove(links[i].path);
    }
}

// ---- by genre, year, artist or language ----

std::string Links::releaseOf(const Rule &rule, const std::string &directory) const {
    std::string above = parentOf(directory);
    return above != "/" && rule.parts->matches(nameOf(directory)) ? above : directory;
}

std::optional<std::vector<std::string>> Links::valuesOf(const Rule &rule, const std::string &release) {
    std::vector<std::string> directories{release};
    for (const Entry &entry : _master.vfs.list(release)) {
        if (entry.isDirectory() && rule.parts->matches(entry.name)) {
            directories.push_back(entry.path);
        }
    }
    if (rule.sortBy == SortBy::Language) {
        std::optional<std::vector<std::string>> languages;
        for (const std::string &directory : directories) {
            for (const Entry &file : _master.vfs.list(directory)) {
                std::optional<MediaInfo> info = file.isFile() ? _releases.knownMedia(file) : std::nullopt;
                if (!info) {
                    continue;
                }
                languages = languages ? languages : std::vector<std::string>();
                for (const MediaInfo::Section &stream : info->audio) {
                    auto language = stream.find("Language");
                    if (language != stream.end() && !trim(language->second).empty()) {
                        languages->push_back(languageName(language->second));
                    }
                }
            }
        }
        return languages;
    }
    for (const std::string &directory : directories) {
        for (Audio kind : {Audio::Mp3, Audio::Flac}) {
            if (std::optional<AudioInfo> audio = _releases.audio(kind, directory)) {
                return std::vector{!audio->hasTag ? "" : rule.sortBy == SortBy::Genre ? audio->genre
                        : rule.sortBy == SortBy::Artist ? audio->artist : yearIn(audio->year)};
            }
        }
    }
    return std::nullopt;
}

std::multimap<std::string, std::string> &Links::sortedLinks(const Rule &rule) {
    auto [links, isNew] = _sortedLinks.try_emplace(rule.directory);
    std::optional<Entry> base = isNew ? _master.vfs.find(rule.directory) : std::nullopt;
    if (base && base->isDirectory()) {
        for (const Entry &value : _master.vfs.list(rule.directory)) {
            for (const Entry &link : value.isDirectory() ? linksIn(value.path) : std::vector<Entry>{}) {
                links->second.emplace(link.target, link.path);
            }
        }
    }
    return links->second;
}

void Links::removeSorted(const Rule &rule, const std::string &link) {
    std::erase_if(sortedLinks(rule), [&](const auto &known) { return known.second == link; });
    std::optional<Entry> entry = _master.vfs.find(link);
    if (entry && entry->isLink()) {
        _master.vfs.remove(entry->path);
    }
    std::string value = parentOf(link);
    if (_master.vfs.find(value) && _master.vfs.list(value).empty()) {
        _master.vfs.remove(value);
    }
}

void Links::updateSorted(const Rule &rule, const std::string &release) {
    if (isBelow(release, rule.directory)) {
        return;
    }
    std::optional<std::vector<std::string>> values;
    std::optional<std::string> section = sectionFor(rule, release);
    if (section) {
        try {
            values = valuesOf(rule, release);
        } catch (const SlaveUnavailable &) {
        } catch (const SlaveFailure &) {
        }
        if (!values) {
            return;
        }
    }
    std::set<std::string> names;
    if (section) {
        for (const std::string &value : *values) {
            names.insert(directoryNameOf(value));
        }
        names.erase("");
        if (names.empty()) {
            names.insert(rule.unknown);
        }
    }
    std::set<std::string> wanted;
    for (const std::string &name : names) {
        std::string directory = joinPath(rule.directory, name);
        std::optional<Entry> existing = _master.vfs.find(directory); // maybe in another case
        wanted.insert(joinPath(existing ? existing->path : directory, replaced(
                replaced(rule.linkName, "${dirname}", nameOf(release)), "${section}", *section)));
    }
    std::vector<std::string> old;
    std::set<std::string> known;
    auto &links = sortedLinks(rule);
    for (auto [link, end] = links.equal_range(release); link != end; ++link) {
        if (wanted.count(link->second)) {
            known.insert(link->second);
        } else {
            old.push_back(link->second);
        }
    }
    for (const std::string &link : old) {
        removeSorted(rule, link);
    }
    for (const std::string &path : wanted) {
        if (makeLink(path, release) && !known.count(path)) {
            std::erase_if(links, [&](const auto &link) { return link.second == path; }); // of another release
            links.emplace(release, path);
        }
    }
}

} // namespace drftpd
