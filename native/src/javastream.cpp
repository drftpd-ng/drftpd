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
#include "javastream.h"

#include "util.h"

#include <cstring>
#include <utility>

namespace drftpd::java {

namespace {
enum Tag : uint8_t {
    TC_NULL = 0x70, TC_REFERENCE, TC_CLASSDESC, TC_OBJECT, TC_STRING, TC_ARRAY, TC_CLASS, TC_BLOCKDATA,
    TC_ENDBLOCKDATA, TC_RESET, TC_BLOCKDATALONG, TC_EXCEPTION, TC_LONGSTRING, TC_PROXYCLASSDESC, TC_ENUM
};
constexpr uint32_t BASE_HANDLE = 0x7E0000;

bool isAllowed(const std::string &name) {
    static const char *allowed[] = {
            "java.lang.String", "[Ljava.lang.String;", "[Ljava.lang.Object;", "java.util.ArrayList",
            "java.util.Collections$UnmodifiableList", "java.util.Collections$UnmodifiableRandomAccessList",
            "java.util.Collections$UnmodifiableCollection", "org.drftpd.common.network.AsyncCommandArgument",
            "org.drftpd.common.network.AsyncCommand"};
    for (const char *a : allowed) {
        if (name == a) {
            return true;
        }
    }
    return false;
}
} // namespace

const Peer FROM_MASTER{"the master", isAllowed, 8, 10000, 20000, 128 << 20}; // as MasterStreamFilter; writeSfv has a file
const Peer FROM_SLAVE{"the slave", [](const std::string &) { return true; }, 64, 16 << 20, 64 << 20, 1 << 30};

const std::string STREAM_HEADER("\xAC\xED\x00\x05", 4);

std::string toModifiedUtf8(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    for (size_t pos = 0; pos < s.size();) {
        unsigned char c = s[pos];
        if (c != 0 && c < 0x80) {
            out += char(c);
            pos++;
            continue;
        }
        uint32_t cp = nextCodePoint(s, pos);
        if (cp == 0) {
            out += "\xC0\x80";
        } else if (cp >= 0x10000) {
            cp -= 0x10000;
            for (uint32_t half : {0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF)}) {
                out += char(0xE0 | half >> 12);
                out += char(0x80 | (half >> 6 & 0x3F));
                out += char(0x80 | (half & 0x3F));
            }
        } else {
            appendUtf8(out, cp);
        }
    }
    return out;
}

std::string fromModifiedUtf8(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    uint32_t high = 0;
    auto flushHigh = [&] {
        if (high) {
            appendUtf8(out, 0xFFFD); // half of a pair alone
            high = 0;
        }
    };
    for (size_t i = 0; i < s.size();) {
        unsigned char c = s[i];
        uint32_t unit;
        auto next = [&](size_t n) {
            if (i + n >= s.size() || (s[i + n] & 0xC0) != 0x80) {
                throw ProtocolError("Malformed string in a Java object stream");
            }
            return uint32_t(s[i + n] & 0x3F);
        };
        if (c < 0x80) {
            unit = c;
            i += 1;
        } else if ((c & 0xE0) == 0xC0) {
            unit = uint32_t(c & 0x1F) << 6 | next(1);
            i += 2;
        } else if ((c & 0xF0) == 0xE0) {
            unit = uint32_t(c & 0x0F) << 12 | next(1) << 6 | next(2);
            i += 3;
        } else {
            throw ProtocolError("Malformed string in a Java object stream");
        }
        if (unit >= 0xDC00 && unit <= 0xDFFF && high) {
            appendUtf8(out, 0x10000 + ((high - 0xD800) << 10) + (unit - 0xDC00));
            high = 0;
            continue;
        }
        flushHigh();
        if (unit >= 0xD800 && unit <= 0xDBFF) {
            high = unit;
        } else {
            appendUtf8(out, unit >= 0xDC00 && unit <= 0xDFFF ? 0xFFFD : unit);
        }
    }
    flushHigh();
    return out;
}

// ---- Writer ----

void Writer::int16(uint16_t v) {
    byte(uint8_t(v >> 8));
    byte(uint8_t(v));
}

void Writer::int32(int32_t v) {
    int16(uint16_t(uint32_t(v) >> 16));
    int16(uint16_t(v));
}

void Writer::int64(int64_t v) {
    int32(int32_t(uint64_t(v) >> 32));
    int32(int32_t(v));
}

void Writer::float32(float v) {
    int32_t bits;
    memcpy(&bits, &v, sizeof bits);
    int32(bits);
}

void Writer::float64(double v) {
    int64_t bits;
    memcpy(&bits, &v, sizeof bits);
    int64(bits);
}

void Writer::reference(Handle handle) {
    byte(TC_REFERENCE);
    int32(int32_t(BASE_HANDLE + handle));
}

void Writer::string(std::string_view utf8) {
    auto known = _strings.find(utf8);
    if (known != _strings.end()) {
        reference(known->second);
        return;
    }
    std::string text = toModifiedUtf8(utf8);
    _strings.emplace(utf8, _next++);
    if (text.size() <= 0xFFFF) {
        byte(TC_STRING);
        int16(uint16_t(text.size()));
    } else {
        byte(TC_LONGSTRING);
        int64(int64_t(text.size()));
    }
    _out += text;
}

void Writer::classDesc(const ClassDesc *desc) {
    if (!desc) {
        null();
        return;
    }
    auto known = _classes.find(desc);
    if (known != _classes.end()) {
        reference(known->second);
        return;
    }
    byte(TC_CLASSDESC);
    int16(uint16_t(strlen(desc->name)));
    _out += desc->name;
    int64(desc->serialVersionUid);
    _classes.emplace(desc, _next++);
    byte(desc->flags);
    int16(uint16_t(desc->fields.size()));
    for (const Field &f : desc->fields) {
        byte(uint8_t(f.type));
        int16(uint16_t(strlen(f.name)));
        _out += f.name;
        if (f.signature) {
            string(f.signature);
        }
    }
    endBlockData();
    classDesc(desc->super);
}

Writer::Handle Writer::object(const ClassDesc &desc) {
    byte(TC_OBJECT);
    classDesc(&desc);
    return _next++;
}

void Writer::bytes(std::string_view data) {
    static const ClassDesc BYTES{"[B", -5984413125824719648LL, SERIALIZABLE, {}, nullptr};
    array(BYTES, int32_t(data.size()));
    _out += data;
}

void Writer::enumValue(const ClassDesc &desc, const char *name) {
    byte(TC_ENUM);
    classDesc(&desc);
    _next += 2; // the constant and its name, which Java does not accept as a reference to an earlier string
    byte(TC_STRING);
    int16(uint16_t(strlen(name)));
    _out += name;
}

void Writer::array(const ClassDesc &desc, int32_t length) {
    byte(TC_ARRAY);
    classDesc(&desc);
    _next++;
    int32(length);
}

void Writer::blockInt(int32_t value) {
    byte(TC_BLOCKDATA);
    byte(4);
    int32(value);
}

std::string Writer::finish() {
    byte(TC_RESET);
    _next = 0;
    _classes.clear();
    _strings.clear();
    return std::exchange(_out, {});
}

// ---- Reader ----

void Reader::refuse(const std::string &what) const {
    throw ProtocolError(std::string("Refused a message of ") + _peer.name + ": " + what);
}

std::string Reader::bytes(size_t n) {
    _bytes += n;
    if (_bytes > _peer.maxBytes) {
        refuse("too large");
    }
    std::string s(n, '\0');
    if (n) {
        _source(s.data(), n);
    }
    return s;
}

uint8_t Reader::u8() {
    char c;
    _source(&c, 1);
    return uint8_t(c);
}

uint16_t Reader::u16() {
    uint16_t high = u8();
    return uint16_t(high << 8 | u8());
}

int32_t Reader::i32() {
    uint32_t high = u16();
    return int32_t(high << 16 | u16());
}

int64_t Reader::i64() {
    uint64_t high = uint32_t(i32());
    return int64_t(high << 32 | uint32_t(i32()));
}

void Reader::header() {
    if (bytes(4) != STREAM_HEADER) {
        throw ProtocolError(std::string("No Java object stream came from ") + _peer.name);
    }
}

ValuePtr Reader::message() {
    _objects = 0;
    _bytes = 0;
    uint8_t tag;
    while ((tag = u8()) == TC_RESET) {
        _handles.clear();
    }
    return contentOf(tag, 1);
}

void Reader::count(int depth) {
    if (depth > _peer.maxDepth) {
        refuse("nested too deep");
    }
    if (++_objects > _peer.maxObjects) {
        refuse("too many objects");
    }
}

Reader::Handle &Reader::handle(uint32_t id) {
    if (id < BASE_HANDLE || id - BASE_HANDLE >= _handles.size()) {
        refuse("Invalid reference");
    }
    return _handles[id - BASE_HANDLE];
}

ValuePtr Reader::content(int depth) {
    return contentOf(u8(), depth);
}

ValuePtr Reader::string(size_t length) {
    auto value = std::make_shared<Value>();
    value->kind = Value::String;
    value->text = fromModifiedUtf8(bytes(length));
    _handles.push_back({value, nullptr});
    return value;
}

ValuePtr Reader::contentOf(uint8_t tag, int depth) {
    count(depth);
    switch (tag) {
        case TC_NULL:
            return nullptr;
        case TC_REFERENCE: {
            ValuePtr value = handle(uint32_t(i32())).value;
            if (!value) {
                refuse("Unexpected reference to a class");
            }
            return value;
        }
        case TC_STRING:
            return string(u16());
        case TC_LONGSTRING: {
            uint64_t length = uint64_t(i64());
            if (length > _peer.maxBytes) {
                refuse("string of " + std::to_string(length) + " bytes");
            }
            return string(length);
        }
        case TC_OBJECT: {
            DescPtr desc = classDesc(depth);
            if (!desc) {
                refuse("Object without a class");
            }
            auto value = std::make_shared<Value>();
            value->kind = Value::Object;
            value->text = desc->name;
            for (DescPtr base = desc->super; base; base = base->super) {
                value->bases.push_back(base->name);
            }
            _handles.push_back({value, nullptr});
            classData(desc, *value, depth);
            return value;
        }
        case TC_ARRAY: {
            DescPtr desc = classDesc(depth);
            auto value = std::make_shared<Value>();
            value->kind = Value::Array;
            value->text = desc ? desc->name : "";
            _handles.push_back({value, nullptr});
            int32_t length = i32();
            if (length < 0 || length > _peer.maxArrayLength) {
                refuse("array of " + std::to_string(length) + " elements");
            }
            char type = value->text.size() > 1 ? value->text[1] : 0;
            if (type == 'B') {
                value->data = bytes(size_t(length));
                return value;
            }
            if (type != 'L' && type != '[') {
                for (int32_t i = 0; i < length; i++) {
                    primitive(type); // no message needs them
                }
                return value;
            }
            for (int32_t i = 0; i < length; i++) {
                value->items.push_back(content(depth + 1));
            }
            return value;
        }
        case TC_ENUM: {
            if (!classDesc(depth)) {
                refuse("Enum without a class");
            }
            auto value = std::make_shared<Value>();
            value->kind = Value::Enum;
            _handles.push_back({value, nullptr});
            ValuePtr name = content(depth + 1);
            if (!name || name->kind != Value::String) {
                refuse("Enum without a name");
            }
            value->text = name->text;
            return value;
        }
        default:
            refuse("Unexpected data (" + std::to_string(tag) + ")");
    }
}

Reader::DescPtr Reader::classDesc(int depth) {
    uint8_t tag = u8();
    if (tag == TC_NULL) {
        return nullptr;
    }
    count(depth);
    if (tag == TC_REFERENCE) {
        DescPtr desc = handle(uint32_t(i32())).desc;
        if (!desc) {
            refuse("Invalid class reference");
        }
        return desc;
    }
    if (tag != TC_CLASSDESC) {
        refuse("Unexpected class description");
    }
    auto desc = std::make_shared<Desc>();
    desc->name = fromModifiedUtf8(bytes(u16()));
    if (!_peer.allows(desc->name)) {
        refuse("class " + desc->name + " is not part of the master/slave protocol");
    }
    i64(); // serialVersionUID
    _handles.push_back({nullptr, desc});
    desc->flags = u8();
    uint16_t fields = u16();
    for (int i = 0; i < fields; i++) {
        char type = char(u8());
        std::string name = fromModifiedUtf8(bytes(u16()));
        if (type == 'L' || type == '[') {
            content(depth + 1); // the signature
        }
        desc->fields.emplace_back(type, name);
    }
    if (u8() != TC_ENDBLOCKDATA) {
        refuse("Unexpected class annotation");
    }
    desc->super = classDesc(depth + 1);
    return desc;
}

int64_t Reader::primitive(char type) {
    switch (type) {
        case 'B': return int8_t(u8());
        case 'Z': return u8();
        case 'C': return u16();
        case 'S': return int16_t(u16());
        case 'I': case 'F': return i32();
        case 'J': case 'D': return i64();
        default: refuse("Unknown field type");
    }
}

void Reader::classData(const DescPtr &desc, Value &object, int depth) {
    if (desc->super) {
        classData(desc->super, object, depth);
    }
    if (!(desc->flags & SERIALIZABLE)) {
        refuse("Unsupported class " + desc->name);
    }
    for (const auto &[type, name] : desc->fields) {
        if (type == 'L' || type == '[') {
            ValuePtr value = content(depth + 1);
            // An exception without a cause refers to itself there: kept like that, it would never be freed
            object.fields[name] = value.get() == &object ? nullptr : value;
        } else {
            object.numbers[name] = primitive(type);
        }
    }
    if (desc->flags & WRITE_METHOD) {
        uint8_t tag;
        while ((tag = u8()) != TC_ENDBLOCKDATA) {
            if (tag == TC_BLOCKDATA) {
                bytes(u8());
            } else {
                object.items.push_back(contentOf(tag, depth + 1));
            }
        }
    }
}

} // namespace drftpd::java
