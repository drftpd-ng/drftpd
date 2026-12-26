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
#include "json.h"

#include "util.h"

#include <cerrno>
#include <charconv>
#include <cstring>
#include <fcntl.h>
#include <map>
#include <sys/stat.h>
#include <unistd.h>

namespace drftpd {

class JsonParser {
public:
    explicit JsonParser(std::string_view text) : _s(text) {}

    Json parse() {
        Json value = parseValue(0);
        space();
        if (_pos != _s.size()) {
            fail("text after the end");
        }
        if (_hasReferences) {
            std::map<std::string, Json> objects;
            collect(value, objects);
            resolve(value, objects, 0);
        }
        return value;
    }

private:
    [[noreturn]] void fail(const std::string &what) {
        throw JsonError("Invalid JSON at byte " + std::to_string(_pos) + ": " + what);
    }

    void space() {
        while (_pos < _s.size() && strchr(" \t\r\n", _s[_pos])) {
            _pos++;
        }
    }

    bool take(char c) {
        space();
        if (_pos < _s.size() && _s[_pos] == c) {
            _pos++;
            return true;
        }
        return false;
    }

    void expect(char c) {
        if (!take(c)) {
            fail(std::string("expected ") + c);
        }
    }

    uint32_t hex4() {
        uint32_t value = 0;
        if (_pos + 4 > _s.size()
                || std::from_chars(&_s[_pos], &_s[_pos] + 4, value, 16).ptr != &_s[_pos] + 4) {
            fail("invalid \\u");
        }
        _pos += 4;
        return value;
    }

    std::string parseString() {
        expect('"');
        std::string out;
        while (_pos < _s.size()) {
            char c = _s[_pos++];
            if (c == '"') {
                return out;
            }
            if (c != '\\') {
                out += c;
                continue;
            }
            char e = _pos < _s.size() ? _s[_pos++] : 0;
            switch (e) {
                case 'b': out += '\b'; break;
                case 'f': out += '\f'; break;
                case 'n': out += '\n'; break;
                case 'r': out += '\r'; break;
                case 't': out += '\t'; break;
                case '"': case '\\': case '/': out += e; break;
                case 'u': {
                    uint32_t unit = hex4();
                    if (unit >= 0xD800 && unit < 0xDC00 && _s.substr(_pos, 2) == "\\u") {
                        _pos += 2;
                        uint32_t low = hex4();
                        unit = low >= 0xDC00 && low < 0xE000 ? 0x10000 + ((unit - 0xD800) << 10) + low - 0xDC00
                                : 0xFFFD;
                    } else if (unit >= 0xD800 && unit < 0xE000) {
                        unit = 0xFFFD;
                    }
                    appendUtf8(out, unit);
                    break;
                }
                default: fail("invalid escape");
            }
        }
        fail("string without an end");
    }

    Json parseValue(int depth) {
        if (depth > 200) {
            fail("nested too deep");
        }
        space();
        if (_pos == _s.size()) {
            fail("unexpected end");
        }
        Json value;
        char c = _s[_pos];
        if (c == '"') {
            return Json(parseString());
        }
        if (take('{')) {
            value._kind = Json::Object;
            if (take('}')) {
                return value;
            }
            do {
                std::string name = parseString();
                expect(':');
                _hasReferences = _hasReferences || name == "@ref";
                value._members.emplace_back(std::move(name), parseValue(depth + 1));
            } while (take(','));
            expect('}');
            return value;
        }
        if (take('[')) {
            value._kind = Json::Array;
            if (take(']')) {
                return value;
            }
            do {
                value._items.push_back(parseValue(depth + 1));
            } while (take(','));
            expect(']');
            return value;
        }
        size_t start = _pos;
        while (_pos < _s.size() && (isalnum(static_cast<unsigned char>(_s[_pos])) || strchr("+-.", _s[_pos]))) {
            _pos++;
        }
        value._text = _s.substr(start, _pos - start);
        if (value._text == "true" || value._text == "false") {
            value._kind = Json::Bool;
        } else if (value._text == "null") {
            value._text.clear();
        } else if (!value._text.empty() && (isdigit(static_cast<unsigned char>(c)) || c == '-')) {
            value._kind = Json::Number;
        } else {
            fail("unexpected text");
        }
        return value;
    }

    // An object that is used twice is written once with an "@id", and with "@ref" the other times
    static void collect(Json &value, std::map<std::string, Json> &objects) {
        for (Json &item : value._items) {
            collect(item, objects);
        }
        for (auto &member : value._members) {
            collect(member.second, objects);
        }
        for (size_t i = 0; i < value._members.size(); i++) {
            if (value._members[i].first == "@id") {
                std::string id = value._members[i].second.text();
                value._members.erase(value._members.begin() + long(i));
                objects[id] = value;
                break;
            }
        }
    }

    void resolve(Json &value, const std::map<std::string, Json> &objects, int depth) {
        if (const Json *id = value.find("@ref")) {
            auto it = objects.find(id->text());
            if (it == objects.end() || depth > 50 || ++_resolved > 100000) {
                throw JsonError("Invalid JSON: unusable @ref");
            }
            value = Json(it->second);
        }
        for (Json &item : value._items) {
            resolve(item, objects, depth + 1);
        }
        for (auto &member : value._members) {
            resolve(member.second, objects, depth + 1);
        }
    }

    std::string_view _s;
    size_t _pos = 0;
    bool _hasReferences = false;
    int _resolved = 0;
};

Json Json::object(const std::string &type) {
    Json json;
    json._kind = Object;
    if (!type.empty()) {
        json._members.emplace_back("@type", type);
    }
    return json;
}

Json Json::collection(const std::string &type, std::vector<Json> items) {
    Json json = object(type);
    if (!items.empty()) {
        Json array;
        array._kind = Array;
        array._items = std::move(items);
        json._members.emplace_back("@items", std::move(array));
    }
    return json;
}

Json Json::boxed(const std::string &type, std::string number) {
    Json json = object(type), value;
    value._kind = Number;
    value._text = std::move(number);
    json._members.emplace_back("value", std::move(value));
    return json;
}

Json Json::parse(std::string_view text) {
    return JsonParser(text).parse();
}

int64_t Json::number(int64_t fallback) const {
    if (_kind == Object) {
        return at("value").number(fallback);
    }
    if (_kind != Number) {
        return fallback;
    }
    int64_t value = 0;
    auto [end, error] = std::from_chars(_text.data(), _text.data() + _text.size(), value);
    return error == std::errc() && end == _text.data() + _text.size() ? value : int64_t(real(double(fallback)));
}

double Json::real(double fallback) const {
    if (_kind == Object) {
        return at("value").real(fallback);
    }
    double value = 0;
    return _kind == Number && std::from_chars(_text.data(), _text.data() + _text.size(), value).ec == std::errc()
            ? value : fallback;
}

const Json *Json::find(std::string_view name) const {
    for (const auto &member : _members) {
        if (member.first == name) {
            return &member.second;
        }
    }
    return nullptr;
}

const Json &Json::at(std::string_view name) const {
    static const Json null;
    const Json *value = find(name);
    return value ? *value : null;
}

std::string Json::string(std::string_view name) const {
    const Json &value = at(name);
    return value._kind == String ? value._text : "";
}

void Json::set(std::string_view name, Json value) {
    _kind = Object;
    for (auto &member : _members) {
        if (member.first == name) {
            member.second = std::move(value);
            return;
        }
    }
    _members.emplace_back(name, std::move(value));
}

const std::vector<Json> &Json::items() const {
    return _kind == Object ? at("@items")._items : _items;
}

static void printString(std::string &out, const std::string &text) {
    out += '"';
    for (char c : text) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) {
                    char hex[8];
                    snprintf(hex, sizeof hex, "\\u%04x", c);
                    out += hex;
                } else {
                    out += c;
                }
        }
    }
    out += '"';
}

void Json::print(std::string &out, int indent) const {
    auto line = [&](int level) { (out += '\n').append(size_t(level) * 2, ' '); };
    switch (_kind) {
        case Null: out += "null"; break;
        case Bool: case Number: out += _text; break;
        case String: printString(out, _text); break;
        case Array:
            out += '[';
            for (size_t i = 0; i < _items.size(); i++) {
                out += i ? "," : "";
                line(indent + 1);
                _items[i].print(out, indent + 1);
            }
            if (!_items.empty()) {
                line(indent);
            }
            out += ']';
            break;
        case Object: {
            // the elements of a long[] and the like are on one line
            std::string type = this->type();
            bool primitives = type.size() == 2 && type[0] == '[';
            out += '{';
            for (size_t i = 0; i < _members.size(); i++) {
                out += i ? "," : "";
                line(indent + 1);
                printString(out, _members[i].first);
                out += ": ";
                const Json &value = _members[i].second;
                if (primitives && value._kind == Array && !value._items.empty()) {
                    out += '[';
                    line(indent + 2);
                    for (size_t j = 0; j < value._items.size(); j++) {
                        out += j ? "," : "";
                        value._items[j].print(out, 0);
                    }
                    line(indent + 1);
                    out += ']';
                } else {
                    value.print(out, indent + 1);
                }
            }
            if (!_members.empty()) {
                line(indent);
            }
            out += '}';
            break;
        }
    }
}

std::string Json::print() const {
    std::string out;
    print(out, 0);
    return out;
}

std::string readFile(const std::string &path) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        throw std::runtime_error("Unable to open " + path + ": " + errnoText(errno));
    }
    std::string content;
    char buffer[16384];
    ssize_t n;
    while ((n = read(fd, buffer, sizeof buffer)) > 0 || (n < 0 && errno == EINTR)) {
        content.append(buffer, n > 0 ? size_t(n) : 0);
    }
    int error = errno;
    close(fd);
    if (n < 0) {
        throw std::runtime_error("Unable to read " + path + ": " + errnoText(error));
    }
    return content;
}

void replaceFile(const std::string &path, const std::string &content) {
    size_t slash = path.rfind('/');
    std::string temporary = (slash == std::string::npos ? "" : path.substr(0, slash + 1)) + ".tmp-XXXXXX";
    int fd = mkostemp(temporary.data(), O_CLOEXEC);
    if (fd < 0) {
        throw std::runtime_error("Unable to write " + path + ": " + errnoText(errno));
    }
    bool ok = fchmod(fd, 0644) == 0;
    for (size_t done = 0; ok && done < content.size();) {
        ssize_t n = write(fd, content.data() + done, content.size() - done);
        if (n > 0) {
            done += size_t(n);
        } else if (errno != EINTR) {
            ok = false;
        }
    }
    ok = ok && fsync(fd) == 0;
    int error = errno;
    ok = close(fd) == 0 && ok;
    if (!ok || rename(temporary.c_str(), path.c_str()) != 0) {
        error = ok ? errno : error;
        unlink(temporary.c_str());
        throw std::runtime_error("Unable to write " + path + ": " + errnoText(error));
    }
}

} // namespace drftpd
