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
#include "metadata.h"

namespace drftpd {

static const char MAP[] = "org.drftpd.common.dynamicdata.KeyedMap";
static const char KEY[] = "org.drftpd.common.dynamicdata.Key";

Metadata Metadata::fromJson(const Json &json) {
    Metadata metadata;
    const std::vector<Json> &keys = json.at("@keys").items(), &values = json.at("@items").items();
    for (size_t i = 0; i < keys.size() && i < values.size(); i++) {
        metadata._items.push_back({keys[i].string("_owner"), keys[i].string("_key"), values[i]});
    }
    return metadata;
}

Json Metadata::toJson() const {
    Json map = Json::object(MAP);
    if (!_items.empty()) {
        std::vector<Json> keys, values;
        for (const Item &item : _items) {
            Json key = Json::object(KEY);
            key.set("_key", item.key);
            key.set("_owner", item.owner);
            keys.push_back(std::move(key));
            values.push_back(item.value);
        }
        map.set("@keys", Json::collection("", std::move(keys)).at("@items"));
        map.set("@items", Json::collection("", std::move(values)).at("@items"));
    }
    return map;
}

const Json *Metadata::find(std::string_view owner, std::string_view key) const {
    for (const Item &item : _items) {
        if (item.key == key && item.owner == owner) {
            return &item.value;
        }
    }
    return nullptr;
}

void Metadata::set(std::string_view owner, std::string_view key, Json value) {
    if (const Json *old = find(owner, key)) {
        *const_cast<Json *>(old) = std::move(value);
    } else {
        _items.push_back({std::string(owner), std::string(key), std::move(value)});
    }
}

std::optional<Json> Metadata::remove(std::string_view owner, std::string_view key) {
    for (size_t i = 0; i < _items.size(); i++) {
        if (_items[i].key == key && _items[i].owner == owner) {
            Json value = std::move(_items[i].value);
            _items.erase(_items.begin() + long(i));
            return value;
        }
    }
    return std::nullopt;
}

} // namespace drftpd
