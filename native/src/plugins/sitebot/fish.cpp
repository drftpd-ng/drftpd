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
#include "fish.h"

#include "net.h"

#include <algorithm>
#include <bit>
#include <openssl/bn.h>
#include <openssl/evp.h>
#include <openssl/rand.h>

namespace drftpd {

namespace {

constexpr uint32_t PI[] = {
#include "blowfish.inc"
};
static_assert(std::size(PI) == 18 + 4 * 256);

const std::string ECB_DIGITS = "./0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
const std::string BASE64_DIGITS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/** The prime of DH1080, as its authors wrote it: 135 bytes. The generator is 2. */
const std::string PRIME = "++ECLiPSE+is+proud+to+present+latest+FiSH+release+featuring+even+more+security+for+you+++shouts"
                          "+go+out+to+TMG+for+helping+to+generate+this+cool+sophie+germain+prime+number++++/C32L";
constexpr size_t DH_BYTES = 135;

/** All complete bytes; nothing when there is another character. */
std::optional<std::string> bytesOf(const std::string &digits) {
    std::string bytes;
    uint32_t bits = 0;
    int count = 0;
    for (char c : digits) {
        size_t value = BASE64_DIGITS.find(c);
        if (value == std::string::npos) {
            return std::nullopt;
        }
        bits = bits << 6 | uint32_t(value);
        count += 6;
        if (count >= 8) {
            count -= 8;
            bytes += char(bits >> count & 0xFF);
        }
    }
    return bytes;
}

std::string withoutPadding(std::string text) {
    text.resize(text.find_last_not_of('=') + 1);
    return text;
}

uint32_t wordAt(const std::string &bytes, size_t pos) {
    auto byte = [&](size_t i) { return uint32_t(uint8_t(bytes[pos + i])); };
    return byte(0) << 24 | byte(1) << 16 | byte(2) << 8 | byte(3);
}

void append(std::string &bytes, uint32_t word) {
    for (int shift = 24; shift >= 0; shift -= 8) {
        bytes += char(word >> shift & 0xFF);
    }
}

/** With zeros at the end, so that it is a number of blocks, at least one. */
std::string inBlocks(std::string text) {
    text.resize((std::max<size_t>(text.size(), 1) + Blowfish::BLOCK - 1) / Blowfish::BLOCK * Blowfish::BLOCK);
    return text;
}

/** Up to the first zero. When the end is missing it may be in the middle of a letter. */
FishKey::Text textOf(const std::string &decrypted, bool isCut) {
    std::string text = decrypted.substr(0, decrypted.find('\0'));
    for (size_t less = 0; less <= (isCut ? 3 : 0) && less <= text.size(); less++) {
        if (std::string shorter = text.substr(0, text.size() - less); isValidUtf8(shorter)) {
            return {shorter, isCut};
        }
    }
    std::string result;
    for (char c : text) {
        appendUtf8(result, uint8_t(c)); // ISO-8859-1
    }
    return {result, isCut};
}

using Number = std::unique_ptr<BIGNUM, decltype(&BN_free)>;

Number numberOf(const std::string &bytes) {
    return Number(BN_bin2bn(reinterpret_cast<const unsigned char *>(bytes.data()), int(bytes.size()), nullptr), BN_free);
}

const BIGNUM *prime() {
    static const Number number = numberOf(*bytesOf(PRIME));
    return number.get();
}

/** base to the power of exponent, as 135 bytes. */
std::string power(const BIGNUM *base, const BIGNUM *exponent) {
    std::unique_ptr<BN_CTX, decltype(&BN_CTX_free)> context(BN_CTX_new(), BN_CTX_free);
    Number result(BN_new(), BN_free);
    std::string bytes(DH_BYTES, '\0');
    if (!context || !result || !BN_mod_exp(result.get(), base, exponent, prime(), context.get())
            || BN_bn2binpad(result.get(), reinterpret_cast<unsigned char *>(bytes.data()), int(DH_BYTES)) < 0) {
        throw std::runtime_error("DH1080 failed: " + opensslError());
    }
    return bytes;
}

} // namespace

std::string base64(std::string_view bytes) {
    std::string text((bytes.size() + 2) / 3 * 4 + 1, '\0');
    text.resize(size_t(EVP_EncodeBlock(reinterpret_cast<unsigned char *>(text.data()),
                                       reinterpret_cast<const unsigned char *>(bytes.data()), int(bytes.size()))));
    return text;
}

std::optional<std::string> fromBase64(const std::string &text) {
    std::optional<std::string> bytes = bytesOf(withoutPadding(text));
    return bytes && base64(*bytes) == text ? bytes : std::nullopt;
}

// ---- Blowfish ----

Blowfish::Blowfish(const std::string &key) {
    if (key.empty()) {
        throw std::invalid_argument("The Blowfish key is empty");
    }
    const size_t length = std::min<size_t>(key.size(), _p.size() * 4);
    size_t next = 0;
    for (size_t i = 0; i < _p.size(); i++) {
        uint32_t word = 0;
        for (int byte = 0; byte < 4; byte++, next++) {
            word = word << 8 | uint8_t(key[next % length]);
        }
        _p[i] = PI[i] ^ word;
    }
    for (size_t i = 0; i < 4 * 256; i++) {
        _s[i / 256][i % 256] = PI[_p.size() + i];
    }
    uint32_t left = 0, right = 0;
    for (size_t i = 0; i < _p.size(); i += 2) {
        encrypt(left, right);
        _p[i] = left;
        _p[i + 1] = right;
    }
    for (auto &box : _s) {
        for (size_t i = 0; i < box.size(); i += 2) {
            encrypt(left, right);
            box[i] = left;
            box[i + 1] = right;
        }
    }
}

uint32_t Blowfish::mix(uint32_t x) const {
    return ((_s[0][x >> 24] + _s[1][x >> 16 & 0xFF]) ^ _s[2][x >> 8 & 0xFF]) + _s[3][x & 0xFF];
}

void Blowfish::encrypt(uint32_t &left, uint32_t &right) const {
    for (size_t round = 0; round < 16; round++) {
        left ^= _p[round];
        right ^= mix(left);
        std::swap(left, right);
    }
    std::swap(left, right);
    right ^= _p[16];
    left ^= _p[17];
}

void Blowfish::decrypt(uint32_t &left, uint32_t &right) const {
    for (size_t round = 17; round > 1; round--) {
        left ^= _p[round];
        right ^= mix(left);
        std::swap(left, right);
    }
    std::swap(left, right);
    right ^= _p[1];
    left ^= _p[0];
}

// ---- lines ----

std::string nameOf(FishKey::Mode mode) {
    return mode == FishKey::Cbc ? "cbc" : "ecb";
}

std::optional<FishKey::Mode> modeNamed(const std::string &name) {
    return equalsIgnoreCase(name, "cbc") ? std::optional(FishKey::Cbc)
            : equalsIgnoreCase(name, "ecb") ? std::optional(FishKey::Ecb) : std::nullopt;
}

bool FishKey::isEncrypted(const std::string &line) {
    return line.starts_with("+OK ") || line.starts_with("mcps ");
}

size_t FishKey::room(size_t characters) const {
    const size_t prefix = _mode == Cbc ? 5 : 4;
    if (characters <= prefix) {
        return 0;
    }
    characters -= prefix;
    if (_mode == Ecb) {
        return characters / 12 * Blowfish::BLOCK;
    }
    size_t blocks = characters / 4 * 3 / Blowfish::BLOCK;
    return blocks > 0 ? (blocks - 1) * Blowfish::BLOCK : 0;
}

std::string FishKey::encrypt(const std::string &text) const {
    std::string result;
    if (_mode == Ecb) {
        const std::string plain = inBlocks(text);
        for (size_t pos = 0; pos < plain.size(); pos += Blowfish::BLOCK) {
            uint32_t left = wordAt(plain, pos), right = wordAt(plain, pos + 4);
            _cipher.encrypt(left, right);
            for (uint32_t word : {right, left}) {
                for (int digit = 0; digit < 6; digit++, word >>= 6) {
                    result += ECB_DIGITS[word & 0x3F];
                }
            }
        }
        return "+OK " + result;
    }
    // The first block is random, and the other side drops it: it takes the place of an initialization vector
    std::string plain(Blowfish::BLOCK, '\0');
    if (RAND_bytes(reinterpret_cast<unsigned char *>(plain.data()), int(plain.size())) != 1) {
        throw std::runtime_error("No random numbers: " + opensslError());
    }
    plain += text.empty() ? "" : inBlocks(text);
    uint32_t lastLeft = 0, lastRight = 0;
    for (size_t pos = 0; pos < plain.size(); pos += Blowfish::BLOCK) {
        lastLeft ^= wordAt(plain, pos);
        lastRight ^= wordAt(plain, pos + 4);
        _cipher.encrypt(lastLeft, lastRight);
        append(result, lastLeft);
        append(result, lastRight);
    }
    return "+OK *" + base64(result);
}

std::optional<FishKey::Text> FishKey::decryptCbc(std::string payload) const {
    payload = withoutPadding(payload);
    bool isCut = payload.size() % 4 == 1;
    payload.resize(payload.size() - isCut);
    std::optional<std::string> bytes = bytesOf(payload);
    if (!bytes || bytes->size() < 2 * Blowfish::BLOCK) {
        return std::nullopt;
    }
    isCut = isCut || bytes->size() % Blowfish::BLOCK != 0;
    std::string plain;
    for (size_t pos = Blowfish::BLOCK; pos + Blowfish::BLOCK <= bytes->size(); pos += Blowfish::BLOCK) {
        uint32_t left = wordAt(*bytes, pos), right = wordAt(*bytes, pos + 4);
        _cipher.decrypt(left, right);
        append(plain, left ^ wordAt(*bytes, pos - Blowfish::BLOCK));
        append(plain, right ^ wordAt(*bytes, pos - Blowfish::BLOCK + 4));
    }
    return textOf(plain, isCut);
}

std::optional<FishKey::Text> FishKey::decryptEcb(std::string payload) const {
    const bool isCut = payload.size() % 12 != 0;
    payload.resize(payload.size() / 12 * 12);
    if (payload.empty()) {
        return std::nullopt;
    }
    std::string plain;
    for (size_t pos = 0; pos < payload.size(); pos += 12) {
        uint32_t words[2] = {0, 0}; // right, left
        for (size_t digit = 0; digit < 12; digit++) {
            size_t value = ECB_DIGITS.find(payload[pos + digit]);
            if (value == std::string::npos) {
                return std::nullopt;
            }
            words[digit / 6] |= uint32_t(value) << digit % 6 * 6;
        }
        _cipher.decrypt(words[1], words[0]);
        append(plain, words[1]);
        append(plain, words[0]);
    }
    return textOf(plain, isCut);
}

std::optional<FishKey::Text> FishKey::decrypt(const std::string &line) const {
    if (!isEncrypted(line)) {
        return std::nullopt;
    }
    std::string payload = line.substr(line.find(' ') + 1);
    payload = payload.substr(0, payload.find(' '));
    if (payload.starts_with("*")) {
        return decryptCbc(payload.substr(1));
    }
    return _mode == Ecb || _takesEcb ? decryptEcb(payload) : std::nullopt;
}

// ---- DH1080 ----

Dh1080::Dh1080() : _private(BN_new()) {
    if (!_private || !BN_priv_rand(_private, 1079, BN_RAND_TOP_ONE, BN_RAND_BOTTOM_ANY) || !BN_clear_bit(_private, 0)) {
        BN_clear_free(_private);
        throw std::runtime_error("DH1080 failed: " + opensslError());
    }
}

Dh1080::~Dh1080() {
    BN_clear_free(_private);
}

std::string Dh1080::publicKey() const {
    Number generator(BN_new(), BN_free);
    BN_set_word(generator.get(), 2);
    return base64(power(generator.get(), _private)) + "A"; // the others have always sent one digit too many
}

bool Dh1080::isValid(const std::string &publicKey) {
    std::optional<std::string> bytes = bytesOf(publicKey);
    if (!bytes || bytes->size() != DH_BYTES) {
        return false;
    }
    Number number = numberOf(*bytes), last(BN_dup(prime()), BN_free);
    BN_sub_word(last.get(), 1);
    int bits = 0;
    for (char c : *bytes) {
        bits += std::popcount(uint8_t(c));
    }
    return bits > 1 && BN_cmp(number.get(), last.get()) < 0; // not a power of 2, nor -1
}

std::optional<std::string> Dh1080::sharedKey(const std::string &otherPublicKey) const {
    if (!isValid(otherPublicKey)) {
        return std::nullopt;
    }
    std::string secret = power(numberOf(*bytesOf(otherPublicKey)).get(), _private);
    unsigned char hash[EVP_MAX_MD_SIZE];
    unsigned length = 0;
    if (!EVP_Digest(secret.data(), secret.size(), hash, &length, EVP_sha256(), nullptr)) {
        throw std::runtime_error("DH1080 failed: " + opensslError());
    }
    return withoutPadding(base64({reinterpret_cast<const char *>(hash), length}));
}

std::optional<Dh1080::Message> Dh1080::parse(const std::string &notice) {
    std::vector<std::string> words;
    for (const std::string &word : split(trim(notice), ' ')) {
        if (!word.empty()) {
            words.push_back(word);
        }
    }
    if (words.size() < 2 || words.size() > 3) {
        return std::nullopt;
    }
    std::string mode = words.size() == 3 ? words[2] : "";
    if (words[0].size() > 4 && equalsIgnoreCase(words[0].substr(words[0].size() - 4), "_cbc")) {
        if (!mode.empty() && !equalsIgnoreCase(mode, "cbc")) {
            return std::nullopt;
        }
        mode = "CBC";
        words[0].resize(words[0].size() - 4);
    }
    if (words[0] != "DH1080_INIT" && words[0] != "DH1080_FINISH") {
        return std::nullopt;
    }
    return Message{words[0] == "DH1080_INIT", words[1], mode};
}

Exchanges::Pending *Exchanges::find(const std::string &nick) {
    std::erase_if(_pending, [now = Clock::now()](const auto &entry) { return entry.second.end <= now; });
    auto pending = _pending.find(nick);
    return pending == _pending.end() ? nullptr : &pending->second;
}

std::shared_ptr<Dh1080> Exchanges::start(const std::string &nick) {
    if (find(nick)) {
        return nullptr;
    }
    auto exchange = std::make_shared<Dh1080>();
    _pending[nick] = {exchange, Clock::now() + std::chrono::milliseconds(TIMEOUT_MILLIS)};
    return exchange;
}

std::shared_ptr<Dh1080> Exchanges::finish(const std::string &nick) {
    Pending *pending = find(nick);
    auto exchange = pending ? pending->exchange : nullptr;
    if (exchange) {
        _pending.erase(nick);
    }
    return exchange;
}

bool Exchanges::refuse(const std::string &nick) {
    Pending *pending = find(nick);
    if (!pending || !pending->exchange) {
        return false;
    }
    pending->exchange = nullptr;
    return true;
}

void Exchanges::cancel(const std::string &nick) {
    _pending.erase(nick);
}

} // namespace drftpd
