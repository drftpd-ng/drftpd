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
#include "bot.h"
#include "limits.h"
#include "master.h"

#include <memory>
#include <vector>

namespace drftpd {

class AnnounceConfig;

/** The IRC bots: config/plugins/irc.conf, irc.announce.conf and config/commands/irc. */
class SiteBot : public plugin::Plugin {
public:
    explicit SiteBot(Master &master) : _master(master) {}
    /** Whether irc.conf has activated=true. */
    static bool isActivated();

    void load(Host &host) override;
    void reload() override;
    void unload() override;

private:
    struct One { // bot
        std::string directory; // empty for the first one
        std::unique_ptr<IrcBot> bot;
        std::shared_ptr<const AnnounceConfig> announces;
    };
    static Properties settings(const std::string &directory, const std::string &file);
    static std::shared_ptr<const CommandBlocks> commands(const std::string &directory);
    std::shared_ptr<const AnnounceConfig> announces(const One &one, const BotConfig &config) const;
    void announce(const std::string &type, const std::string &path, const Master::Announcement &write);

    /** The bot of that name, or the only one; null when there is none. */
    IrcBot *bot(const std::string &name) const;
    /** Takes the name from the words when there is more than one bot. */
    IrcBot *takeBot(std::vector<std::string> &words, Reply &problem) const;

    // the user with this password; nothing when it is wrong or there were too many wrong ones
    std::optional<User> login(const std::string &name, const std::string &password, const Call &call);
    void tellInvite(IrcBot &bot, const std::string &nick, const User &user, bool isAllowed);

    Reply showKeys(Call &call);
    Reply setKey(Call &call);
    Reply control(Call &call);
    std::optional<Reply> identify(Call &call);
    std::optional<Reply> forgetIdent(Call &call);
    std::optional<Reply> inviteFromIrc(Call &call);
    Reply inviteFromSite(Call &call);

    Master &_master;
    std::vector<One> _bots; // the same ones after load()
    mutable std::mutex _mutex; // for announces
    PasswordThrottle _throttle;
    std::string _farewell; // for QUIT
};

} // namespace drftpd
