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

#include <cstdint>
#include <stdexcept>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

/** The files in userdata, as DrFTPD 5.0 writes them with json-io: Java objects with their class in "@type". */
namespace drftpd {

struct JsonError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

class Json {
public:
    enum Kind { Null, Bool, Number, String, Object, Array };
    using Member = std::pair<std::string, Json>;

    Json() = default;
    Json(const char *text) : _kind(String), _text(text) {}
    Json(std::string text) : _kind(String), _text(std::move(text)) {}
    Json(int64_t value) : _kind(Number), _text(std::to_string(value)) {}
    Json(bool value) : _kind(Bool), _text(value ? "true" : "false") {}
    /** A Java object. */
    static Json object(const std::string &type);
    /** A Java collection. */
    static Json collection(const std::string &type, std::vector<Json> items);
    /** An int, float or date, which json-io wraps when the field has no type of its own. */
    static Json boxed(const std::string &type, std::string number);

    static Json parse(std::string_view text); // throws JsonError
    std::string print() const;

    Kind kind() const { return _kind; }
    bool isNull() const { return _kind == Null; }
    const std::string &text() const { return _text; } // of a string or number
    /** The number, also of a boxed one; the fallback for anything else. */
    int64_t number(int64_t fallback = 0) const;
    double real(double fallback = 0) const;
    bool isTrue() const { return _kind == Bool && _text == "true"; }

    const std::vector<Member> &members() const { return _members; }
    std::vector<Member> &members() { return _members; }
    const Json *find(std::string_view name) const;
    const Json &at(std::string_view name) const; // null when missing
    std::string string(std::string_view name) const; // empty when missing
    void set(std::string_view name, Json value);
    /** The elements of an array or of a Java collection. */
    const std::vector<Json> &items() const;
    std::string type() const { return string("@type"); }

private:
    friend class JsonParser;
    void print(std::string &out, int indent) const;

    Kind _kind = Null;
    std::string _text;
    std::vector<Member> _members;
    std::vector<Json> _items;
};

/** Reads a whole file; throws std::runtime_error. */
std::string readFile(const std::string &path);
/** Replaces the file in one step, so that a crash leaves the old or the new one. Throws std::runtime_error. */
void replaceFile(const std::string &path, const std::string &content);

} // namespace drftpd
