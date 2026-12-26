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
#pragma once

#include "drftpd/plugin.h"
#include "master.h"
#include "pattern.h"
#include "releases.h"

#include <set>

namespace drftpd {

/**
 * Asks the slaves for what mediainfo tells about new videos. Deletes broken ones, shows bars in listings, and nukes
 * releases whose audio is in other languages than the section allows. config/plugins/mediainfo.conf
 */
class MediaBar : public plugin::Plugin {
public:
    explicit MediaBar(Master &master) : _releases(master), _master(master) {}

    void load(Host &host) override;
    void reload() override;

private:
    struct LanguageRule {
        std::vector<std::string> allowed; // in lower case
        bool nukesUnknown;
        int multiplier;

        bool allows(const std::string &language) const;
        bool isBroken(const std::vector<std::string> &languages) const;
    };
    struct Settings {
        std::set<std::string, IgnoreCaseLess> excludedSections, extensions;
        bool hasBar, isDirectory;
        std::map<std::string, LanguageRule, IgnoreCaseLess> rules; // by section
        std::vector<Pattern> exemptNames;
        std::string nuker;
    };

    std::string sectionOf(const std::string &directory) const;
    /** Nothing when it is not known. Deletes a file that is not valid. */
    std::optional<MediaInfo> infoOf(const Entry &file);
    void afterUpload(Call &call, Reply &reply);
    void announce(const Entry &file, const MediaInfo &info) const; // for IRC
    void checkLanguage(const Settings &settings, const MediaInfo &info, const std::string &directory);
    std::vector<plugin::File> listing(const std::string &directory);
    std::vector<std::string> barsOf(const Entry &file);
    std::shared_ptr<const Settings> settings();

    Releases _releases;
    Master &_master;
    std::mutex _mutex;
    std::shared_ptr<const Settings> _settings;
};

} // namespace drftpd
