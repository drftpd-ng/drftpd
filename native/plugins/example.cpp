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
#include <drftpd/plugin.h>

#include <mutex>

/**
 * An example of a plugin: it counts the uploads into each directory, shows the number in the listing, and refuses
 * files that nobody wants.
 *
 *     c++ -std=c++20 -O2 -fPIC -shared -I<drftpd>/include -o plugins/example.so example.cpp
 *
 * config/plugins.conf:              plugin.1=example
 * config/plugins/example.conf:      refused=.exe .tmp
 * config/commands/ftp/example.conf: SITE UPLOADS {
 *                                       handler example.uploads
 *                                       perms *
 *                                       help Shows how many files were uploaded into a directory.
 *                                       help.specific SITE UPLOADS [<directory>]
 *                                   }
 */
namespace {

using namespace drftpd::plugin;

class Example : public Plugin {
public:
    void load(Host &host) override {
        _host = &host;
        readSettings();
        host.addCommand("example.uploads", [this](const Request &request) { return showCount(request); });
        host.before("STOR", [this](const Request &request) { return checkName(request.argument); });
        host.after("STOR", [](const Request &request, Reply &reply) {
            if (reply.code == 226) {
                reply.add("Thank you, " + request.user + "!");
            }
        });
        host.listen([this](const Event &event) {
            if (event.type == Event::Uploaded) {
                count(parentOf(event.path));
            }
        });
        host.addToListings([this](const std::string &path, const std::vector<File> &) { return statusBar(path); });
    }

    void reload() override { readSettings(); }

private:
    static std::string parentOf(const std::string &path) {
        size_t slash = path.rfind('/');
        return slash == 0 ? "/" : path.substr(0, slash);
    }

    void readSettings() {
        Request words;
        try {
            words.argument = _host->settings("example")["refused"];
        } catch (const Error &) { // without a file nothing is refused
        }
        std::lock_guard lock(_mutex); // commands run in many threads
        _refused = words.words();
    }

    std::optional<Reply> checkName(const std::string &name) {
        std::lock_guard lock(_mutex);
        for (const std::string &end : _refused) {
            if (name.size() >= end.size() && name.compare(name.size() - end.size(), end.size(), end) == 0) {
                return Reply(553, "Files with " + end + " are not wanted here");
            }
        }
        return std::nullopt; // go on
    }

    /** The number is kept with the directory, so it moves with it and survives a restart. */
    void count(const std::string &directory) {
        try {
            int count = std::stoi(_host->data(directory, "uploads").value_or("0")) + 1;
            _host->setData(directory, "uploads", std::to_string(count));
        } catch (const Error &e) { // deleted already
            _host->log(Level::Debug, e.what());
        }
    }

    std::vector<File> statusBar(const std::string &path) {
        std::optional<std::string> count = _host->data(path, "uploads");
        if (!count) {
            return {};
        }
        File bar;
        bar.type = File::Directory;
        bar.name = "[ " + *count + " uploads ]";
        bar.owner = bar.group = "drftpd";
        return {bar};
    }

    Reply showCount(const Request &request) {
        std::string directory = request.argument.empty() ? request.directory : request.argument;
        std::optional<File> file = _host->find(directory);
        if (!file || file->type != File::Directory || _host->isHidden(request.user, file->path)) {
            return Reply(550, directory + " is not a directory");
        }
        return Reply(200, file->path + ": " + _host->data(file->path, "uploads").value_or("0") + " uploads");
    }

    Host *_host = nullptr;
    std::mutex _mutex;
    std::vector<std::string> _refused;
};

} // namespace

DRFTPD_PLUGIN(Example, "example", "1.0")
