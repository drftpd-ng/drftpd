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

#include "json.h"

#include <optional>

/** The KeyedMap of the 5.0 data files: values by the Java class that owns them and a key. */
namespace drftpd {

class Metadata {
public:
    struct Item {
        std::string owner, key;
        Json value;
    };

    static Metadata fromJson(const Json &json);
    Json toJson() const;

    const Json *find(std::string_view owner, std::string_view key) const;
    void set(std::string_view owner, std::string_view key, Json value);
    /** The value that was there. */
    std::optional<Json> remove(std::string_view owner, std::string_view key);
    bool empty() const { return _items.empty(); }
    const std::vector<Item> &items() const { return _items; }

private:
    std::vector<Item> _items;
};

} // namespace drftpd
