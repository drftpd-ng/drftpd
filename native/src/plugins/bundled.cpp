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

#include "bundled.h"

#include "archive.h"
#include "autofreespace.h"
#include "autonuke.h"
#include "dailystats.h"
#include "dupecheck.h"
#include "find.h"
#include "imdb.h"
#include "jobs.h"
#include "links.h"
#include "master.h"
#include "mediabar.h"
#include "mirror.h"
#include "nukefilter.h"
#include "prebw.h"
#include "raceleader.h"
#include "requests.h"
#include "rulescheck.h"
#include "sitebot/sitebot.h"
#include "speedtests.h"
#include "srrbuilder.h"
#include "sysop.h"
#include "traffic.h"
#include "trial.h"
#include "tvmaze.h"
#include "zipscript.h"

#include <filesystem>
#include <set>
#include <sstream>

namespace drftpd {

void addBundledPlugins(Master &master) {
    auto exists = [](const std::string &name) {
        return std::filesystem::exists(configPath(name)) || std::filesystem::exists(configPath(name) + ".dist");
    };
    std::set<std::string> disabled;
    if (exists("plugins.conf")) {
        std::istringstream names(Properties::loadConfig("plugins.conf").get("disabled", ""));
        for (std::string name; names >> name;) {
            disabled.insert(name);
        }
    }
    auto add = [&](std::unique_ptr<plugin::Plugin> plugin, const std::string &name) {
        bool isOn = !disabled.count(name) && exists("plugins/" + name + ".conf");
        if (isOn) {
            master.plugins.add(std::move(plugin), name);
        }
        return isOn;
    };
    add(std::make_unique<AutoFreeSpace>(master), "autofreespace");
    add(std::make_unique<AutoNuke>(master), "autonuke");
    add(std::make_unique<DupeCheck>(master), "dupecheck");
    add(std::make_unique<Links>(master), "links");
    add(std::make_unique<MediaBar>(master), "mediainfo");
    add(std::make_unique<NukeFilter>(master), "nukefilter");
    add(std::make_unique<Requests>(master), "request");
    add(std::make_unique<RulesCheck>(master), "rulescheck");
    add(std::make_unique<SpeedTestNet>(master), "speedtest.net");
    add(std::make_unique<SpeedTestUploads>(master), "speedtest");
    add(std::make_unique<SrrBuilder>(master), "srr");
    add(std::make_unique<Traffic>(master), "traffic");
    add(std::make_unique<Trial>(master), "trial");
    add(std::make_unique<Zipscript>(master), "zipscript");
    if (!disabled.count("sitebot") && SiteBot::isActivated()) {
        master.plugins.add(std::make_unique<SiteBot>(master), "sitebot");
        // These only tell something on IRC
        add(std::make_unique<DailyStats>(master), "dailystats");
        add(std::make_unique<PreBandwidth>(master), "prebw");
        add(std::make_unique<RaceLeader>(master), "raceleader");
        add(std::make_unique<Sysop>(master), "sysop");
    }
    auto jobs = std::make_unique<Jobs>(master);
    Jobs &queue = *jobs;
    bool hasJobs = add(std::move(jobs), "jobs");
    if (hasJobs) {
        add(std::make_unique<Mirror>(master, queue), "mirror");
        add(std::make_unique<Archive>(master, queue), "archive");
    }
    auto find = std::make_unique<Find>(master, hasJobs ? &queue : nullptr);
    Find *options = disabled.count("find") ? nullptr : find.get();
    add(std::make_unique<Imdb>(master, options), "imdb");
    add(std::make_unique<TvMaze>(master, options), "tvmaze");
    if (options) { // it has no .conf of its own
        master.plugins.add(std::move(find), "find");
    }
}

} // namespace drftpd
