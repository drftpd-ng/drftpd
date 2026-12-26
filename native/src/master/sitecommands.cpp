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
#include "master.h"

#include <algorithm>
#include <set>

/** General commands: about the protocol, the texts, and the master itself. */
namespace drftpd {

namespace {

std::string upper(std::string text) {
    std::transform(text.begin(), text.end(), text.begin(), [](unsigned char c) { return char(toupper(c)); });
    return text;
}

std::optional<Reply> feat(Call &call) {
    std::string text = "211-Extensions supported:\r\n";
    if (call.master.controlTls) {
        text += " AUTH TLS\r\n CPSV\r\n PBSZ\r\n SSCN\r\n";
    }
    for (const char *feature : {"PRET", "EPRT", "EPSV", "EPSV ADDRESS", "CLNT", "NOOP",
            "MLST type*,x.crc32*,size*,modify*,unix.owner*,unix.group*,x.slaves*,x.xfertime*", "SITE XDUPE"}) {
        text += std::string(" ") + feature + "\r\n";
    }
    call.session.printText(text + "211 End\r\n");
    return std::nullopt;
}

Reply opts(Call &call) {
    std::vector<std::string> words = call.words();
    if (words.empty()) {
        return replies::syntaxError();
    }
    std::string option = upper(words[0]), value = words.size() > 1 ? upper(words.back()) : "";
    if (option == "EPSV") {
        if (words.size() < 2 || words.size() > 3 || upper(words[1]) != "ADDRESS"
                || (words.size() == 3 && value != "ON" && value != "OFF")) {
            return {501, "Syntax: OPTS EPSV ADDRESS [ON|OFF]"};
        }
        call.session.epsvAddress = value != "OFF";
        return {200, call.session.epsvAddress ? "EPSV ADDRESS enabled" : "EPSV ADDRESS disabled"};
    }
    if (option != "UTF8") {
        return {501, "OPTS is not implemented for " + option};
    }
    if (words.size() == 2 && value == "ON") {
        return {200, "UTF8 set to on"};
    }
    if (words.size() == 2 && value == "OFF") {
        return {504, "UTF8 can not be turned off, pathnames are passed through unchanged"};
    }
    return replies::syntaxError();
}

/** The text file that the block of the command names. */
Reply textFile(Call &call) {
    if (!call.argument.empty()) {
        return replies::syntaxError();
    }
    try {
        return replies::ok().add(loadText(call.setting("file", "")));
    } catch (const std::runtime_error &e) {
        return {200, std::string("IO Error: ") + e.what()};
    }
}

Reply helpFor(Call &call) {
    auto blocks = call.session.commandBlocks();
    std::string name = upper(call.argument);
    auto block = blocks->find(name);
    block = block == blocks->end() ? blocks->find("SITE " + name) : block;
    if (block == blocks->end()) {
        return replies::syntaxError().add("The " + call.argument + " command does not exist");
    }
    auto text = block->second.find("help.specific");
    return replies::ok().add(text == block->second.end()
            ? "Bug your siteop to add help for the \"" + call.argument + "\" command"
            : fillTemplate(text->second, {{"command", name}}));
}

Reply help(Call &call) {
    if (!call.argument.empty()) {
        return helpFor(call);
    }
    std::set<std::string> hidden;
    for (const std::string &name : split(call.setting("nohelp", ""), ',')) {
        hidden.insert(upper(trim(name)));
    }
    auto blocks = call.session.commandBlocks();
    std::map<std::string, std::string> lines;
    size_t width = 0;
    for (const auto &[name, block] : *blocks) {
        auto text = block.find("help");
        if (!call.master.commands.isAvailable(block) || (text == block.end() && hidden.count(name))) {
            continue;
        }
        std::string shown = name;
        std::transform(shown.begin(), shown.end(), shown.begin(), [](unsigned char c) { return char(tolower(c)); });
        lines[shown] = text == block.end() ? shown + " does not have any help, bug your siteop" : text->second;
        width = std::max(width, shown.size());
    }
    Reply reply = replies::ok();
    reply.add(call.session.text("help.header"));
    for (const auto &[name, text] : lines) {
        reply.add(std::string(width - name.size(), ' ') + name + " : " + text);
    }
    return reply.add(call.session.text("help.footer"));
}

Reply siteList(Call &call) {
    User user = call.account();
    Reply reply = replies::ok();
    try {
        Entry target = call.master.files.get(user, resolvePath(call.session.directory(), call.argument));
        std::vector<Entry> entries{target};
        if (target.isDirectory()) {
            entries = call.master.files.list(user, target.path);
        }
        for (const Entry &e : entries) {
            std::string slaves;
            for (const std::string &slave : e.slaves) {
                slaves += (slaves.empty() ? "" : ",") + slave;
            }
            reply.add(std::string(e.isDirectory() ? "directory " : e.isLink() ? "link      " : "file      ") + e.path
                    + (e.isLink() ? " -> " + e.target : "") + " [" + e.user + "/" + e.group + "] "
                    + std::to_string(e.size) + " bytes, " + formatDate(e.lastModified)
                    + (slaves.empty() ? "" : ", on " + slaves));
        }
    } catch (const VfsError &e) {
        return {200, e.what()};
    }
    return reply;
}

Reply reload(Call &call) {
    std::string all;
    for (const std::string &error : call.master.reload()) {
        all += (all.empty() ? "" : "; ") + error;
    }
    return all.empty() ? replies::ok() : Reply(200, all);
}

Reply siteSections(Call &call) {
    Reply reply = replies::ok();
    for (const Section &section : call.master.sections()->all(call.master.vfs)) {
        if (call.master.files.isHidden(call.account(), section.path, true)) {
            continue;
        }
        reply.add(call.session.text("section", {{"section", section.name}, {"sectioncolor", section.name},
                                                {"path", section.current}}));
    }
    return reply;
}

Reply shutdown(Call &call) {
    call.master.shutdown(call.argument.empty() ? "Service shutdown issued by " + call.user : call.argument);
    return replies::ok();
}

/** There is no index apart from the file system in memory. */
Reply indexStatus(Call &call) {
    auto [count, isComplete] = call.master.vfs.entryCount();
    Reply reply = replies::ok();
    reply.add("Entries in the index: " + std::to_string(count) + (isComplete ? "" : ", still reading the rest"));
    return reply;
}

Reply noIndex(Call &) {
    return replies::ok().add("There is nothing to do: searches look at the file system in memory, not at an index");
}

} // namespace

void addSiteCommands(Commands &commands) {
    commands.add("Dummy.doDUMMY", [](Call &call) {
        if (call.name == "CLNT") {
            call.session.setClient(call.argument);
        }
        return replies::ok();
    });
    commands.add("Misc.doABOR", [](Call &call) { // nothing of this session runs now
        call.session.abortOthers();
        return Reply(226, "ABOR command successful");
    });
    commands.add("Misc.doFEAT", feat);
    commands.add("Misc.doOPTS", opts);
    commands.add("Misc.doSITE_HELP", help);
    commands.add("Misc.doSITE_STAT", [](Call &call) {
        return call.argument.empty() ? replies::ok().add(call.session.text("statusline")) : replies::badParameter();
    });
    commands.add("Misc.doSITE_TIME", [](Call &call) {
        return call.argument.empty() ? Reply(200, "Server time is: " + formatDate(nowMillis()))
                                     : replies::syntaxError();
    });
    commands.add("Misc.doSITE_VERS", [](Call &) { return Reply(200, displayVersion()); });
    commands.add("Textoutput.doTEXT_OUTPUT", textFile);
    commands.add("Sections.doSITE_SECTIONS", siteSections);
    commands.add("IndexManager.doIndexStatus", indexStatus);
    commands.add("IndexManager.doRebuildIndex", noIndex);
    commands.add("IndexManager.doRefreshIndex", noIndex);
    commands.add("SiteManagementHandler.doSITE_LIST", siteList);
    commands.add("SiteManagementHandler.doSITE_RELOAD", reload);
    commands.add("SiteManagementHandler.doSITE_SHUTDOWN", shutdown);
}

} // namespace drftpd
