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

#include "rulescheck.h"

#include "zipscript.h"

#include "session.h"

#include <filesystem>
#include <fstream>

namespace drftpd {

namespace {

const std::string RESULT_CLASS = "org.drftpd.rulescheck.master.metadata.RulesCheckResult";
const std::string STAGE_CLASS = "org.drftpd.rulescheck.master.metadata.StageResult";
const std::string VIOLATION_CLASS = "org.drftpd.rulescheck.master.metadata.RuleViolation";
const std::string DIRECTORY = "plugins/rulescheck/";
constexpr size_t MOST_TEXT = 200;

/** For a reply or the log: names come from users. */
std::string clean(std::string text) {
    std::replace_if(text.begin(), text.end(), [](unsigned char c) { return c < 32 || c == 127; }, '?');
    if (text.size() > MOST_TEXT) {
        size_t end = MOST_TEXT;
        while ((text[end] & 0xC0) == 0x80) { // not within a character
            --end;
        }
        text = text.substr(0, end) + "...";
    }
    return text;
}

int numberFrom(const Properties &config, const std::string &key, int fallback, int most) {
    std::string value = trim(config.get(key, ""));
    if (value.empty()) {
        return fallback;
    }
    if (value.size() < 9 && value.find_first_not_of("0123456789") == std::string::npos) {
        int number = std::stoi(value);
        if (number >= 1 && number <= most) {
            return number;
        }
    }
    logWarn("rulescheck.conf: " + key + "=" + value + " is not a number from 1 to " + std::to_string(most) + ", using "
            + std::to_string(fallback));
    return fallback;
}

std::vector<std::string> fileNames(const Properties &config) {
    static const Pattern KEY("ruleset\\.([1-9][0-9]{0,5})"), NAME("[A-Za-z0-9_-][A-Za-z0-9._-]*\\.rules");
    std::map<int, std::string> files;
    for (const auto &[key, value] : config.all()) {
        std::string file = trim(value);
        if (std::optional<std::vector<std::string>> groups = KEY.groups(key)) {
            if (!NAME.matches(file)) {
                logWarn("rulescheck.conf: " + key + "=" + file + " is not the name of a .rules file in config/"
                        + DIRECTORY);
            } else {
                files[std::stoi((*groups)[1])] = file;
            }
        } else if (key.starts_with("ruleset")) {
            logWarn("rulescheck.conf: ignoring " + key + ", rule sets are ruleset.1, ruleset.2 and so on");
        }
    }
    std::vector<std::string> names;
    for (const auto &[number, file] : files) {
        if (std::find(names.begin(), names.end(), file) == names.end()) {
            names.push_back(file);
        } else {
            logWarn("rulescheck.conf: " + file + " is there twice");
        }
    }
    return names;
}

} // namespace

// ---- the configuration ----

void RulesCheck::load(Host &) {
    reload();
    auto addCommand = [&](const char *name, Reply (RulesCheck::*command)(Call &)) {
        _master.commands.add(std::string("RulesCheckCommands.doSITE_") + name, [this, command](Call &call) -> Reply {
            try {
                return (this->*command)(call);
            } catch (const PatternError &e) {
                return {550, std::string("Cannot find the rule set of this directory: ") + e.what()};
            }
        });
    };
    addCommand("RULESET", &RulesCheck::rules);
    addCommand("RULESCHECK", &RulesCheck::checkCommand);
    _master.commands.after("MKD", 50, [this](Call &call, Reply &reply) {
        if (reply.code == 257) {
            checkNew(resolvePath(call.session.directory(), call.argument), call, reply);
        }
    });
    _master.commands.after("SITE PRE", 50, [this](Call &call, Reply &reply) {
        if (reply.code == 250 && !call.released.empty()) {
            checkNew(call.released, call, reply);
        }
    });
}

void RulesCheck::reload() {
    Properties config = Properties::loadConfig("plugins/rulescheck.conf");
    auto settings = std::make_shared<Settings>();
    settings->isOn = config.isTrue("enabled", false);
    settings->mostAnnounced = numberFrom(config, "announce.max.rules", 3, 50);
    std::string strongest = lowerCase(trim(config.get("actions.max", "warn")));
    if (strongest == "info") {
        settings->strongest = RuleSet::Action::Info;
    } else if (strongest != "warn") {
        logWarn("rulescheck.conf: actions.max=" + strongest + " is not info or warn, using warn");
    }
    RuleLimits limits;
    limits.fileKb = numberFrom(config, "limits.file.kb", limits.fileKb, 10240);
    limits.rules = numberFrom(config, "limits.rules", limits.rules, 10000);
    limits.regexLength = numberFrom(config, "limits.regex.length", limits.regexLength, 10000);
    auto before = this->settings();
    for (const std::string &name : fileNames(config)) {
        settings->files.push_back(loadFile(name, limits, *before));
    }
    std::lock_guard lock(_mutex);
    _settings = settings;
}

RulesCheck::RuleFile RulesCheck::loadFile(const std::string &name, const RuleLimits &limits,
                                          const Settings &before) const {
    RuleFile file{name, nullptr, ""};
    try {
        std::string path = configPath(DIRECTORY + name);
        if (!std::filesystem::exists(path)) {
            path += ".dist";
        }
        if (!std::filesystem::is_regular_file(path)) {
            throw RuleFileError(name, 0, "file not found in config/" + DIRECTORY);
        }
        // one byte more than allowed is enough to tell that it is too large
        std::ifstream in(path, std::ios::binary);
        std::string content(size_t(limits.fileKb) * 1024 + 1, '\0');
        in.read(content.data(), std::streamsize(content.size()));
        content.resize(size_t(in.gcount()));
        file.set = std::make_shared<RuleSet>(RuleSet::parse(nameOf(path), content, limits));
        logInfo("Release rules LOADED " + name + " set=" + file.set->name() + "/" + file.set->version() + " rules="
                + std::to_string(file.set->rules().size()));
    } catch (const RuleFileError &e) {
        file.error = clean(e.what());
        for (const RuleFile &old : before.files) {
            if (old.name == name) {
                file.set = old.set;
            }
        }
        logWarn("Release rules REJECTED "
                + (file.set ? "version " + file.set->version() + " loaded before stays in use"
                            : std::string("the rule set is disabled")) + ": " + file.error);
    }
    return file;
}

std::shared_ptr<const RulesCheck::Settings> RulesCheck::settings() const {
    std::lock_guard lock(_mutex);
    return _settings;
}

std::shared_ptr<const RuleSet> RulesCheck::Settings::find(const std::string &directory) const {
    for (const RuleFile &file : files) {
        if (file.set && file.set->isFor(directory)) {
            return file.set;
        }
    }
    return nullptr;
}

// ---- the check ----

/** Directly in its section, or in the directory of a date. */
bool RulesCheck::isRelease(const Entry &entry) const {
    if (!entry.isDirectory() || entry.path == "/" || parentOf(entry.path) == "/"
            || entry.name.starts_with(Nukes::PREFIX)) {
        return false;
    }
    std::optional<Section> section = _master.sections()->of(entry.path);
    if (!section) {
        return false;
    }
    std::string parent = parentOf(entry.path);
    return lowerCase(section->isDated ? parentOf(parent) : parent) == lowerCase(section->path);
}

std::string RulesCheck::Violation::text() const {
    return rule + " [" + action + "] " + message + (detail.empty() ? "" : " (" + detail + ")");
}

std::optional<RulesCheck::Result> RulesCheck::check(const std::string &path) const {
    auto settings = this->settings();
    std::shared_ptr<const RuleSet> set = settings->find(path);
    if (!set) {
        return std::nullopt;
    }
    Result result{set->name(), set->version(), nameOf(path), "", {}, {}};
    RuleSet::Result checked = set->check(result.name);
    for (const RuleSet::Finding &finding : checked.failed) {
        result.violations.push_back({finding.rule->id, nameOf(std::min(finding.rule->action, settings->strongest)),
                                     finding.rule->message, clean(finding.detail)});
    }
    for (const RuleSet::Finding &finding : checked.unknown) {
        result.unknown.push_back(finding.rule->id);
    }
    result.status = checked.isExempt ? "skipped" : !result.violations.empty() ? "fail"
                  : !result.unknown.empty() ? "unknown" : "pass";
    return result;
}

Json RulesCheck::Result::toJson() const {
    std::vector<Json> failed, notChecked(unknown.begin(), unknown.end());
    for (const Violation &violation : violations) {
        Json json = Json::object(VIOLATION_CLASS);
        json.set("_ruleId", violation.rule);
        json.set("_action", violation.action);
        json.set("_message", violation.message);
        json.set("_detail", violation.detail);
        failed.push_back(json);
    }
    Json json = Json::object(STAGE_CLASS);
    json.set("_ruleSet", set);
    json.set("_version", version);
    json.set("_checkedName", name);
    json.set("_time", nowMillis());
    json.set("_status", status);
    json.set("_violations", Json::collection("java.util.ArrayList", failed));
    json.set("_unknownRules", Json::collection("java.util.ArrayList", notChecked));
    return json;
}

std::optional<RulesCheck::Result> RulesCheck::checkAndStore(const Entry &release, const std::string &user) {
    std::optional<Result> result = check(release.path);
    std::optional<Json> stored = _master.vfs.metadata(release.path, RESULT_CLASS, "rulescheck");
    if (!result) {
        if (stored) {
            _master.vfs.setMetadata(release.path, RESULT_CLASS, "rulescheck", std::nullopt);
        }
        return result;
    }
    if (!stored) {
        stored = Json::object(RESULT_CLASS);
    }
    Json stages = stored->at("_stages");
    if (stages.isNull()) {
        stages = Json::object("java.util.LinkedHashMap");
    }
    stages.set("name", result->toJson());
    stored->set("_stages", stages);
    _master.vfs.setMetadata(release.path, RESULT_CLASS, "rulescheck", *stored);

    std::string about = " path=" + clean(release.path) + " set=" + result->set + "/" + result->version;
    for (const Violation &violation : result->violations) {
        logInfo("Release rules VIOLATION" + about + " user=" + user + " " + violation.text());
    }
    if (!result->unknown.empty()) {
        logInfo("Release rules NO RESULT" + about + " rules=" + join(result->unknown, ","));
    }
    announce(release.path, user, *result);
    return result;
}

void RulesCheck::announce(const std::string &path, const std::string &user, const Result &result) const {
    if (result.violations.empty() || !_master.isAnnouncing()) {
        return;
    }
    size_t most = size_t(settings()->mostAnnounced), number = 0;
    std::string rules, messages, action = nameOf(RuleSet::Action::Info);
    for (const Violation &violation : result.violations) {
        if (violation.action == nameOf(RuleSet::Action::Warn)) {
            action = violation.action;
        }
        if (number++ < most) {
            rules += (rules.empty() ? "" : ", ") + violation.rule;
            messages += (messages.empty() ? "" : "; ") + violation.message
                    + (violation.detail.empty() ? "" : " (" + violation.detail + ")");
        }
    }
    std::string more = number > most ? " +" + std::to_string(number - most) + " more" : "";
    std::optional<Section> section = _master.sections()->of(path);
    std::optional<User> account = _master.accounts.user(user);
    std::string group = account ? account->group : "", sectionName = section ? section->name : "";
    RaceNames names(Properties::loadConfig("plugins/zipscript.conf"));
    Values values{{"ruleset", result.set}, {"version", result.version}, {"action", action}, {"ruleid", rules + more},
            {"message", messages + more}, {"stage", "name"}, {"user", names.user(user, group, sectionName)},
            {"group", names.groupOf(user, group, sectionName)}};
    _master.announce("rules.fail", path, [values](Announcer &to) {
        to.say("rulescheck.fail." + values.at("action"), values);
    });
}

void RulesCheck::checkNew(const std::string &path, Call &call, Reply &reply) {
    if (!settings()->isOn) {
        return;
    }
    try {
        std::optional<Entry> entry = _master.vfs.find(path);
        if (!entry || !isRelease(*entry)) {
            return;
        }
        if (std::optional<Result> result = checkAndStore(*entry, call.user)) {
            for (const Violation &violation : result->violations) {
                if (violation.action == nameOf(RuleSet::Action::Warn)) {
                    reply.add("Rules " + result->set + "/" + result->version + " " + violation.text());
                }
            }
        }
    } catch (const std::exception &e) { // the directory is there all the same
        logWarn("Release rules: no result for " + clean(path) + ": " + e.what());
    }
}

// ---- the commands ----

Reply RulesCheck::rules(Call &call) {
    std::string argument = trim(call.argument);
    if (lowerCase(argument) == "-status") {
        User user = call.account();
        if (!Permission(call.setting("status.perms", "=siteop")).allows(&user, _master.accounts)) {
            return replies::denied();
        }
        return status();
    }
    auto settings = this->settings();
    std::string path = resolvePath(call.session.directory(), argument);
    std::shared_ptr<const RuleSet> set = settings->find(path);
    if (!set) {
        return {200, "No rule set applies to " + clean(path)};
    }
    Reply reply = replies::ok();
    reply.add("Rule set " + set->name() + ", version " + set->version());
    for (const RuleSet::Rule &rule : set->rules()) {
        reply.add(rule.id + " [" + nameOf(std::min(rule.action, settings->strongest)) + "] " + rule.type + ": "
                  + rule.message);
    }
    if (!settings->isOn) {
        reply.add("The rules check is off (enabled=false in rulescheck.conf)");
    }
    return reply;
}

Reply RulesCheck::status() const {
    auto settings = this->settings();
    Reply reply = replies::ok();
    if (settings->files.empty()) {
        reply.add("No rule sets in rulescheck.conf");
    }
    for (const RuleFile &file : settings->files) {
        std::string text = file.name + ": ";
        text += file.set ? file.set->name() + ", version " + file.set->version() + ", "
                        + std::to_string(file.set->rules().size()) + " rules" : "DISABLED";
        if (!file.error.empty()) {
            text += (file.set ? ", NEWER FILE REJECTED - " : " - ") + file.error;
        }
        reply.add(text);
    }
    if (!settings->isOn) {
        reply.add("The rules check is off (enabled=false in rulescheck.conf)");
    }
    return reply;
}

Reply RulesCheck::checkCommand(Call &call) {
    std::string argument = trim(call.required());
    size_t space = argument.find(' ');
    std::string option = lowerCase(argument.substr(0, space));
    std::string rest = space == std::string::npos ? "" : trim(argument.substr(space));
    if (option == "-name") {
        size_t end = rest.find(' ');
        std::string name = rest.substr(0, end), directory = end == std::string::npos ? "" : trim(rest.substr(end));
        if (name.empty() || name.find('/') != std::string::npos) {
            throw ImproperUsage();
        }
        std::string path = joinPath(resolvePath(call.session.directory(), directory), name);
        return report(path, check(path));
    }
    bool isDry = option == "-n";
    if (isDry) {
        argument = rest;
    }
    if (argument.empty()) {
        throw ImproperUsage();
    }
    try {
        Entry directory = _master.files.get(call.account(), resolvePath(call.session.directory(), argument));
        if (directory.isDirectory()) {
            if (!isRelease(directory)) {
                return {550, clean(directory.path) + " is not a release directory"};
            }
            return report(directory.path, isDry || !settings()->isOn ? check(directory.path)
                                                                     : checkAndStore(directory, call.user));
        }
    } catch (const VfsError &) {
        // gone, or never there
    }
    return {550, "No such directory: " + clean(argument)};
}

Reply RulesCheck::report(const std::string &path, const std::optional<Result> &result) const {
    if (!result) {
        return {200, "No rule set applies to " + clean(path)};
    }
    Reply reply = replies::ok();
    reply.add(clean(path));
    reply.add("Rule set " + result->set + ", version " + result->version + ": name " + result->status);
    for (const Violation &violation : result->violations) {
        reply.add(violation.text());
    }
    if (!result->unknown.empty()) {
        reply.add("No result: " + join(result->unknown, ", "));
    }
    if (!settings()->isOn) {
        reply.add("The rules check is off (enabled=false in rulescheck.conf)");
    }
    return reply;
}

} // namespace drftpd
