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

#include "util.h"

#include <array>
#include <map>
#include <memory>
#include <optional>
#include <string>

typedef struct bignum_st BIGNUM;

/** The encryption that FiSH and other scripts for IRC clients use: Blowfish, and DH1080 to agree on a key. */
namespace drftpd {

/** Base64 with padding. */
std::string base64(std::string_view bytes);
/** Nothing when it is not exactly what base64() gives for something. */
std::optional<std::string> fromBase64(const std::string &text);

/** The block cipher itself; OpenSSL 3 only has it in a module that is often not installed. */
class Blowfish {
public:
    static constexpr size_t BLOCK = 8;
    explicit Blowfish(const std::string &key); // at most 72 bytes of it count; throws std::invalid_argument without any
    void encrypt(uint32_t &left, uint32_t &right) const;
    void decrypt(uint32_t &left, uint32_t &right) const;

private:
    uint32_t mix(uint32_t x) const;
    std::array<uint32_t, 18> _p;
    std::array<std::array<uint32_t, 256>, 4> _s;
};

/** The key of a channel or a user. Lines are "+OK *<base64>" with CBC and "+OK <text>" with the older ECB. */
class FishKey {
public:
    enum Mode { Cbc, Ecb };
    struct Text {
        std::string text; // UTF-8
        bool isCut;       // the end of the line was missing
    };
    /** With takesEcb it also reads ECB lines in the CBC mode. */
    FishKey(const std::string &key, Mode mode, bool takesEcb) : _cipher(key), _mode(mode), _takesEcb(takesEcb) {}

    std::string encrypt(const std::string &text) const;
    std::optional<Text> decrypt(const std::string &line) const;
    /** How many bytes of text fit in so many characters of a line. */
    size_t room(size_t characters) const;
    static bool isEncrypted(const std::string &line);

private:
    std::optional<Text> decryptCbc(std::string payload) const;
    std::optional<Text> decryptEcb(std::string payload) const;

    const Blowfish _cipher;
    const Mode _mode;
    const bool _takesEcb;
};

std::string nameOf(FishKey::Mode mode); // cbc or ecb
/** cbc or ecb in any case. */
std::optional<FishKey::Mode> modeNamed(const std::string &name);

/** One key exchange, seen from one side. */
class Dh1080 {
public:
    Dh1080();
    ~Dh1080();
    Dh1080(const Dh1080 &) = delete;

    std::string publicKey() const;
    /** The key that both sides get; nothing when the public key of the other side is not valid. */
    std::optional<std::string> sharedKey(const std::string &otherPublicKey) const;
    static bool isValid(const std::string &publicKey);

    /** A notice of the exchange. */
    struct Message {
        bool isInit; // else it is the answer
        std::string publicKey, mode; // the word after the key, often none
    };
    static std::optional<Message> parse(const std::string &notice);

private:
    BIGNUM *_private;
};

/** The exchanges that the bot has started, by the nick. */
class Exchanges {
public:
    static constexpr int64_t TIMEOUT_MILLIS = 60000;

    /** Null when there is one already. */
    std::shared_ptr<Dh1080> start(const std::string &nick);
    /** The one that an answer belongs to, or null. */
    std::shared_ptr<Dh1080> finish(const std::string &nick);
    /** For an answer that can not be used: no new one before the time is over. False when there was none. */
    bool refuse(const std::string &nick);
    void cancel(const std::string &nick);

private:
    struct Pending {
        std::shared_ptr<Dh1080> exchange; // null when it was refused
        Clock::time_point end;
    };
    Pending *find(const std::string &nick);
    std::map<std::string, Pending, IgnoreCaseLess> _pending;
};

} // namespace drftpd
