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
#include <functional>
#include <map>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

/**
 * The part of the Java object serialization format that the master and the slaves use on their connection, so that a
 * C++ slave works with the Java master as it is. It goes away with the last Java part of DrFTPD.
 */
namespace drftpd::java {

struct Field {
    char type;             // B D F I J S Z, or L and [ for objects and arrays
    const char *name;
    const char *signature; // "Ljava/lang/String;", only for L and [
};

/** A class as the Java side knows it. The fields must be in the order Java sorts them: primitives first, by name. */
struct ClassDesc {
    const char *name;
    int64_t serialVersionUid;
    uint8_t flags; // SERIALIZABLE, or SERIALIZABLE | WRITE_METHOD when the class has a writeObject method
    std::vector<Field> fields;
    const ClassDesc *super;
};

constexpr uint8_t SERIALIZABLE = 0x02;
constexpr uint8_t WRITE_METHOD = 0x01;
constexpr uint8_t ENUM = 0x10; // with SERIALIZABLE, for an enum and for java.lang.Enum

/** What a new stream starts with. */
extern const std::string STREAM_HEADER;

/**
 * Builds one message: one object written to the stream, followed by a reset, as ObjectOutputStream.writeObject() and
 * reset() do. The caller writes the fields in the order of the class, those of the superclasses first.
 */
class Writer {
public:
    using Handle = uint32_t;

    Handle object(const ClassDesc &desc); // starts an object
    void array(const ClassDesc &desc, int32_t length);
    void string(std::string_view utf8);
    void bytes(std::string_view data); // a byte[]
    void enumValue(const ClassDesc &desc, const char *name);
    void null() { byte(0x70); }
    void reference(Handle handle);
    void endBlockData() { byte(0x78); } // ends the data of a class that has WRITE_METHOD
    void blockInt(int32_t value);       // an int written by a writeObject method, outside the fields

    void byte(uint8_t v) { _out += char(v); }
    void boolean(bool v) { byte(v ? 1 : 0); }
    void int16(uint16_t v);
    void int32(int32_t v);
    void int64(int64_t v);
    void float32(float v);
    void float64(double v);

    std::string finish(); // the message, with the reset that ends it

private:
    void classDesc(const ClassDesc *desc);

    std::string _out;
    uint32_t _next = 0;
    std::map<const ClassDesc *, Handle> _classes;
    std::map<std::string, Handle, std::less<>> _strings;
};

/** The modified UTF-8 of Java, from and to UTF-8. Invalid bytes become U+FFFD. */
std::string toModifiedUtf8(std::string_view utf8);
std::string fromModifiedUtf8(std::string_view bytes);

struct Value;
using ValuePtr = std::shared_ptr<Value>;

struct Value {
    enum Kind { String, Object, Array, Enum } kind = Object;
    std::string text;                      // String: the text; Enum: its name; otherwise the name of the class
    std::string data;                      // Array of bytes: its content
    std::vector<std::string> bases;        // Object: the names of its superclasses
    std::map<std::string, ValuePtr> fields; // Object: the fields that hold objects (null when they are null)
    std::map<std::string, int64_t> numbers; // Object: the primitive fields, the bits of a float or double
    std::vector<ValuePtr> items;           // Array of objects: the elements; Object: what a writeObject method wrote
};

struct ProtocolError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

/** Who writes the stream, and what one message of it may hold. */
struct Peer {
    const char *name; // for error texts
    bool (*allows)(const std::string &className);
    int maxDepth;
    int32_t maxArrayLength;
    int64_t maxObjects;
    uint64_t maxBytes;
};
extern const Peer FROM_MASTER; // only the classes that the protocol uses, with the limits of the Java slave
extern const Peer FROM_SLAVE;  // any class: nothing is created from it but a Value

/** Reads messages. */
class Reader {
public:
    /** Fills the whole buffer, or throws. */
    using Source = std::function<void(char *, size_t)>;

    Reader(const Peer &peer, Source source) : _peer(peer), _source(std::move(source)) {}

    void header();
    ValuePtr message();

private:
    struct Desc {
        std::string name;
        uint8_t flags = 0;
        std::vector<std::pair<char, std::string>> fields;
        std::shared_ptr<Desc> super;
    };
    using DescPtr = std::shared_ptr<Desc>;
    struct Handle {
        ValuePtr value;
        DescPtr desc;
    };

    uint8_t u8();
    uint16_t u16();
    int32_t i32();
    int64_t i64();
    std::string bytes(size_t n);

    ValuePtr content(int depth);
    ValuePtr contentOf(uint8_t tag, int depth);
    DescPtr classDesc(int depth);
    ValuePtr string(size_t length);
    void classData(const DescPtr &desc, Value &object, int depth);
    int64_t primitive(char type);
    Handle &handle(uint32_t id);
    void count(int depth);

    [[noreturn]] void refuse(const std::string &what) const;

    const Peer &_peer;
    Source _source;
    std::vector<Handle> _handles;
    int64_t _objects = 0;
    uint64_t _bytes = 0;
};

} // namespace drftpd::java
