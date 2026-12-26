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
#include "passwords.h"

#include "util.h"

#include <array>
#include <cstring>
#include <memory>
#include <openssl/bn.h>
#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <stdexcept>
#include <vector>

namespace drftpd {

using Bytes = std::string;

std::string toLatin1(const std::string &utf8) {
    std::string out;
    for (size_t i = 0; i < utf8.size();) {
        uint32_t c = nextCodePoint(utf8, i);
        out += c < 256 ? char(c) : '?';
    }
    return out;
}

std::string fromLatin1(const std::string &latin1) {
    std::string out;
    for (unsigned char c : latin1) {
        appendUtf8(out, c);
    }
    return out;
}

static Bytes randomBytes(size_t n) {
    Bytes bytes(n, '\0');
    if (RAND_bytes(reinterpret_cast<unsigned char *>(bytes.data()), int(n)) != 1) {
        throw std::runtime_error("No random numbers available");
    }
    return bytes;
}

static std::string toHex(const Bytes &bytes) {
    std::string out;
    for (unsigned char c : bytes) {
        out += "0123456789abcdef"[c >> 4];
        out += "0123456789abcdef"[c & 15];
    }
    return out;
}

static bool sameText(const std::string &a, const std::string &b) {
    return a.size() == b.size() && CRYPTO_memcmp(a.data(), b.data(), a.size()) == 0;
}

static Bytes digest(const EVP_MD *type, const Bytes &data) {
    unsigned char out[EVP_MAX_MD_SIZE];
    unsigned length = 0;
    if (!type || EVP_Digest(data.data(), data.size(), out, &length, type, nullptr) != 1) {
        throw std::runtime_error("This digest is not available");
    }
    return Bytes(reinterpret_cast<char *>(out), length);
}

// ---- bcrypt ----

namespace {

/** Blowfish, whose tables are the digits of pi after the point. */
struct Blowfish {
    std::array<uint32_t, 18> p;
    std::array<uint32_t, 1024> s;

    static const Blowfish &initial() {
        static const Blowfish tables = [] {
            // Machin: pi = 16 arctan(1/5) - 4 arctan(1/239), with 64 bits to spare
            const int bits = (18 + 1024) * 32, spare = 64;
            auto free = [](BIGNUM *n) { BN_free(n); };
            using Number = std::unique_ptr<BIGNUM, decltype(free)>;
            auto make = [&] { return Number(BN_new(), free); };
            auto arctan = [&](unsigned inverse, unsigned factor) {
                Number sum = make(), power = make(), term = make();
                BN_set_word(power.get(), factor);
                BN_lshift(power.get(), power.get(), bits + spare);
                BN_div_word(power.get(), inverse);
                BN_copy(sum.get(), power.get());
                for (unsigned n = 3; !BN_is_zero(power.get()); n += 2) {
                    BN_div_word(power.get(), inverse * inverse);
                    BN_copy(term.get(), power.get());
                    BN_div_word(term.get(), n);
                    (n % 4 == 3 ? BN_sub : BN_add)(sum.get(), sum.get(), term.get());
                }
                return sum;
            };
            Number pi = arctan(5, 16), other = arctan(239, 4);
            BN_sub(pi.get(), pi.get(), other.get());
            BN_rshift(pi.get(), pi.get(), spare);
            BN_mask_bits(pi.get(), bits); // without the 3
            std::vector<unsigned char> digits(size_t(bits) / 8);
            BN_bn2binpad(pi.get(), digits.data(), int(digits.size()));
            Blowfish b;
            for (size_t i = 0; i < 18 + 1024; i++) {
                uint32_t word = uint32_t(digits[i * 4]) << 24 | uint32_t(digits[i * 4 + 1]) << 16
                        | uint32_t(digits[i * 4 + 2]) << 8 | digits[i * 4 + 3];
                (i < 18 ? b.p[i] : b.s[i - 18]) = word;
            }
            return b;
        }();
        return tables;
    }

    void encrypt(uint32_t &left, uint32_t &right) const {
        uint32_t l = left ^ p[0], r = right;
        auto f = [this](uint32_t x) {
            return ((s[x >> 24] + s[256 + (x >> 16 & 255)]) ^ s[512 + (x >> 8 & 255)]) + s[768 + (x & 255)];
        };
        for (int i = 1; i <= 16; i += 2) {
            r ^= f(l) ^ p[size_t(i)];
            l ^= f(r) ^ p[size_t(i) + 1];
        }
        left = r ^ p[17];
        right = l;
    }

    static uint32_t word(const Bytes &data, size_t &position) {
        uint32_t w = 0;
        for (int i = 0; i < 4; i++) {
            w = w << 8 | static_cast<unsigned char>(data[position]);
            position = (position + 1) % data.size();
        }
        return w;
    }

    void expand(const Bytes &key, const Bytes &salt) {
        size_t position = 0;
        for (uint32_t &entry : p) {
            entry ^= word(key, position);
        }
        uint32_t l = 0, r = 0;
        position = 0;
        auto fill = [&](uint32_t *entries, size_t n) {
            for (size_t i = 0; i < n; i += 2) {
                if (!salt.empty()) {
                    l ^= word(salt, position);
                    r ^= word(salt, position);
                }
                encrypt(l, r);
                entries[i] = l;
                entries[i + 1] = r;
            }
        };
        fill(p.data(), p.size());
        fill(s.data(), s.size());
    }
};

const char BCRYPT_DIGITS[] = "./ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
const char BASE64_DIGITS[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/** Base64 without padding. */
std::string encode64(const Bytes &bytes, const char *digits) {
    std::string out;
    uint32_t buffer = 0;
    int bits = 0;
    for (unsigned char c : bytes) {
        buffer = buffer << 8 | c;
        for (bits += 8; bits >= 6; bits -= 6) {
            out += digits[buffer >> (bits - 6) & 63];
        }
    }
    if (bits > 0) {
        out += digits[buffer << (6 - bits) & 63];
    }
    return out;
}

Bytes decode64(const std::string &text, const char *digits) {
    Bytes out;
    uint32_t buffer = 0;
    int bits = 0;
    for (char c : text) {
        const char *digit = c ? strchr(digits, c) : nullptr;
        if (!digit) {
            return "";
        }
        buffer = buffer << 6 | uint32_t(digit - digits);
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out += char(buffer >> bits);
        }
    }
    return out;
}

/** "$2a$12$" and salt and hash. The setting is an earlier result, or the part up to the salt. */
std::string bcrypt(const std::string &password, const std::string &setting) {
    if (setting.size() < 29 || setting[0] != '$' || setting[1] != '2' || !strchr("aby", setting[2])
            || setting[3] != '$' || !isdigit(static_cast<unsigned char>(setting[4]))
            || !isdigit(static_cast<unsigned char>(setting[5])) || setting[6] != '$') {
        return "";
    }
    int cost = (setting[4] - '0') * 10 + setting[5] - '0';
    Bytes salt = decode64(setting.substr(7, 22), BCRYPT_DIGITS);
    if (cost < 4 || cost > 20 || salt.size() != 16) {
        return "";
    }
    Bytes key = password.substr(0, 72) + '\0';
    key.resize(std::min<size_t>(key.size(), 72));
    Blowfish state = Blowfish::initial();
    state.expand(key, salt);
    for (uint32_t i = 0; i < 1u << cost; i++) {
        state.expand(key, "");
        state.expand(salt, "");
    }
    static const Bytes text = "OrpheanBeholderScryDoubt";
    Bytes hash;
    size_t position = 0;
    for (int block = 0; block < 3; block++) {
        uint32_t l = Blowfish::word(text, position), r = Blowfish::word(text, position);
        for (int i = 0; i < 64; i++) {
            state.encrypt(l, r);
        }
        for (uint32_t w : {l, r}) {
            for (int shift = 24; shift >= 0; shift -= 8) {
                hash += char(w >> shift);
            }
        }
    }
    hash.pop_back(); // the original leaves out the last byte
    return setting.substr(0, 29) + encode64(hash, BCRYPT_DIGITS);
}

// ---- Argon2id, RFC 9106 ----

class Blake2b {
public:
    explicit Blake2b(size_t length) : _length(length), _h(IV) { _h[0] ^= 0x01010000 ^ length; }

    void add(const Bytes &data) {
        for (char c : data) {
            if (_used == 128) {
                _total += 128;
                compress(false);
                _used = 0;
            }
            _block[_used++] = static_cast<unsigned char>(c);
        }
    }
    void add32(uint32_t value) {
        Bytes bytes;
        for (int i = 0; i < 4; i++) {
            bytes += char(value >> (8 * i));
        }
        add(bytes);
    }
    Bytes finish() {
        _total += _used;
        std::fill(_block.begin() + long(_used), _block.end(), 0);
        compress(true);
        Bytes out;
        for (size_t i = 0; i < _length; i++) {
            out += char(_h[i / 8] >> (8 * (i % 8)));
        }
        return out;
    }

private:
    static constexpr std::array<uint64_t, 8> IV = {0x6a09e667f3bcc908, 0xbb67ae8584caa73b, 0x3c6ef372fe94f82b,
            0xa54ff53a5f1d36f1, 0x510e527fade682d1, 0x9b05688c2b3e6c1f, 0x1f83d9abfb41bd6b, 0x5be0cd19137e2179};

    static uint64_t rotate(uint64_t x, int n) { return x >> n | x << (64 - n); }

    void compress(bool last) {
        static const unsigned char order[10][16] = {
                {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15},
                {14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3},
                {11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4},
                {7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8},
                {9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13},
                {2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9},
                {12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11},
                {13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10},
                {6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5},
                {10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0}};
        uint64_t m[16], v[16];
        for (size_t i = 0; i < 16; i++) {
            m[i] = 0;
            for (size_t j = 0; j < 8; j++) {
                m[i] |= uint64_t(_block[i * 8 + j]) << (8 * j);
            }
        }
        for (size_t i = 0; i < 8; i++) {
            v[i] = _h[i];
            v[i + 8] = IV[i];
        }
        v[12] ^= _total;
        v[14] = last ? ~v[14] : v[14];
        auto mix = [&](int a, int b, int c, int d, uint64_t x, uint64_t y) {
            v[a] += v[b] + x;
            v[d] = rotate(v[d] ^ v[a], 32);
            v[c] += v[d];
            v[b] = rotate(v[b] ^ v[c], 24);
            v[a] += v[b] + y;
            v[d] = rotate(v[d] ^ v[a], 16);
            v[c] += v[d];
            v[b] = rotate(v[b] ^ v[c], 63);
        };
        for (int round = 0; round < 12; round++) {
            const unsigned char *o = order[round % 10];
            mix(0, 4, 8, 12, m[o[0]], m[o[1]]);
            mix(1, 5, 9, 13, m[o[2]], m[o[3]]);
            mix(2, 6, 10, 14, m[o[4]], m[o[5]]);
            mix(3, 7, 11, 15, m[o[6]], m[o[7]]);
            mix(0, 5, 10, 15, m[o[8]], m[o[9]]);
            mix(1, 6, 11, 12, m[o[10]], m[o[11]]);
            mix(2, 7, 8, 13, m[o[12]], m[o[13]]);
            mix(3, 4, 9, 14, m[o[14]], m[o[15]]);
        }
        for (size_t i = 0; i < 8; i++) {
            _h[i] ^= v[i] ^ v[i + 8];
        }
    }

    size_t _length, _used = 0;
    uint64_t _total = 0;
    std::array<uint64_t, 8> _h;
    std::array<unsigned char, 128> _block{};
};



/** The variable length hash H'. */
Bytes longHash(const Bytes &data, size_t length) {
    Blake2b first(std::min<size_t>(length, 64));
    first.add32(uint32_t(length));
    first.add(data);
    Bytes v = first.finish(), out;
    while (length - out.size() > 64) {
        out += v.substr(0, 32);
        Blake2b next(std::min<size_t>(length - out.size(), 64));
        next.add(v);
        v = next.finish();
    }
    return out + v;
}

using Block = std::array<uint64_t, 128>;

Block xorOf(const Block &a, const Block &b) {
    Block out;
    for (size_t i = 0; i < 128; i++) {
        out[i] = a[i] ^ b[i];
    }
    return out;
}

/** The compression function G. */
Block compress(const Block &x, const Block &y) {
    Block r = xorOf(x, y), z = r;
    auto rotate = [](uint64_t v, int n) { return v >> n | v << (64 - n); };
    auto mix = [&](uint64_t &a, uint64_t &b, uint64_t &c, uint64_t &d) {
        auto add = [](uint64_t p, uint64_t q) { return p + q + 2 * uint64_t(uint32_t(p)) * uint32_t(q); };
        a = add(a, b);
        d = rotate(d ^ a, 32);
        c = add(c, d);
        b = rotate(b ^ c, 24);
        a = add(a, b);
        d = rotate(d ^ a, 16);
        c = add(c, d);
        b = rotate(b ^ c, 63);
    };
    auto permute = [&](auto &&at) {
        for (size_t i = 0; i < 4; i++) {
            mix(at(i), at(4 + i), at(8 + i), at(12 + i));
        }
        for (size_t i = 0; i < 4; i++) {
            mix(at(i), at(4 + (i + 1) % 4), at(8 + (i + 2) % 4), at(12 + (i + 3) % 4));
        }
    };
    for (size_t row = 0; row < 8; row++) {
        permute([&](size_t i) -> uint64_t & { return z[row * 16 + i]; });
    }
    for (size_t column = 0; column < 8; column++) {
        permute([&](size_t i) -> uint64_t & { return z[i / 2 * 16 + column * 2 + i % 2]; });
    }
    return xorOf(z, r);
}

Block toBlock(const Bytes &bytes) {
    Block block{};
    for (size_t i = 0; i < 1024; i++) {
        block[i / 8] |= uint64_t(static_cast<unsigned char>(bytes[i])) << (8 * (i % 8));
    }
    return block;
}

struct Argon2 {
    uint32_t memory = 4096, iterations = 3, lanes = 1;

    Bytes hash(const Bytes &password, const Bytes &salt, uint32_t length) const {
        Blake2b start(64);
        for (uint32_t value : {lanes, length, memory, iterations, 0x13u, 2u /* id */}) {
            start.add32(value);
        }
        for (const Bytes &part : {password, salt, Bytes(), Bytes()}) {
            start.add32(uint32_t(part.size()));
            start.add(part);
        }
        Bytes h0 = start.finish();
        const uint32_t segment = memory / (4 * lanes), columns = segment * 4;
        std::vector<Block> blocks(size_t(columns) * lanes);
        auto number = [](uint32_t n) {
            Bytes bytes;
            for (int i = 0; i < 4; i++) {
                bytes += char(n >> (8 * i));
            }
            return bytes;
        };
        for (uint32_t lane = 0; lane < lanes; lane++) {
            for (uint32_t i = 0; i < 2; i++) {
                blocks[lane * columns + i] = toBlock(longHash(h0 + number(i) + number(lane), 1024));
            }
        }
        for (uint32_t pass = 0; pass < iterations; pass++) {
            for (uint32_t slice = 0; slice < 4; slice++) {
                for (uint32_t lane = 0; lane < lanes; lane++) {
                    fill(blocks, pass, slice, lane, segment, columns);
                }
            }
        }
        Block last{};
        for (uint32_t lane = 0; lane < lanes; lane++) {
            last = xorOf(last, blocks[lane * columns + columns - 1]);
        }
        Bytes bytes;
        for (uint64_t word : last) {
            for (int i = 0; i < 8; i++) {
                bytes += char(word >> (8 * i));
            }
        }
        return longHash(bytes, length);
    }

private:
    void fill(std::vector<Block> &blocks, uint32_t pass, uint32_t slice, uint32_t lane, uint32_t segment,
              uint32_t columns) const {
        const bool independent = pass == 0 && slice < 2;
        Block input{}, addresses{};
        const Block zero{};
        if (independent) {
            input[0] = pass;
            input[1] = lane;
            input[2] = slice;
            input[3] = uint64_t(columns) * lanes;
            input[4] = iterations;
            input[5] = 2;
        }
        for (uint32_t i = 0; i < segment; i++) {
            if (independent && i % 128 == 0) {
                input[6]++;
                addresses = compress(zero, compress(zero, input));
            }
            if (pass == 0 && slice == 0 && i < 2) {
                continue;
            }
            uint32_t column = slice * segment + i;
            const Block &previous = blocks[lane * columns + (column + columns - 1) % columns];
            uint64_t random = independent ? addresses[i % 128] : previous[0];
            uint32_t otherLane = pass == 0 && slice == 0 ? lane : uint32_t(random >> 32) % lanes;
            bool same = otherLane == lane;
            uint32_t area = pass == 0 ? slice * segment : columns - segment;
            area = same ? area + i - 1 : area - (i == 0 ? 1 : 0);
            uint64_t x = uint32_t(random);
            x = x * x >> 32;
            uint64_t position = area - 1 - (area * x >> 32);
            uint32_t from = pass == 0 ? 0 : (slice + 1) % 4 * segment;
            const Block &other = blocks[otherLane * columns + (from + position) % columns];
            Block &target = blocks[lane * columns + column];
            Block result = compress(previous, other);
            target = pass == 0 ? result : xorOf(target, result);
        }
    }
};

bool checkArgon2(const std::string &stored, const std::string &password) {
    // $argon2id$v=19$m=4096,t=3,p=1$salt$hash
    std::vector<std::string> parts = split(stored, '$');
    Argon2 argon;
    if (parts.size() != 6 || parts[1] != "argon2id" || parts[2] != "v=19"
            || sscanf(parts[3].c_str(), "m=%u,t=%u,p=%u", &argon.memory, &argon.iterations, &argon.lanes) != 3
            || argon.lanes < 1 || argon.lanes > 64 || argon.memory < 8 * argon.lanes || argon.memory > 1 << 20
            || argon.iterations < 1 || argon.iterations > 100) {
        return false;
    }
    Bytes salt = decode64(parts[4], BASE64_DIGITS), hash = decode64(parts[5], BASE64_DIGITS);
    return hash.size() >= 4 && hash.size() <= 1024 && salt.size() >= 8
            && sameText(argon.hash(password, salt, uint32_t(hash.size())), hash);
}

// ---- glftpd: $salt$PBKDF2-HMAC-SHA1 ----

std::string glftpdHash(const std::string &password, const Bytes &salt) {
    unsigned char out[20];
    if (PKCS5_PBKDF2_HMAC(password.data(), int(password.size()),
            reinterpret_cast<const unsigned char *>(salt.data()), int(salt.size()), 100, EVP_sha1(), sizeof out, out)
            != 1) {
        throw std::runtime_error("PBKDF2 is not available");
    }
    return "$" + toHex(salt) + "$" + toHex(Bytes(reinterpret_cast<char *>(out), sizeof out));
}

const EVP_MD *digestOf(PasswordFormat format) {
    switch (format) {
        case PasswordFormat::Md5: return EVP_md5();
        case PasswordFormat::Sha1: return EVP_sha1();
        case PasswordFormat::Sha256: return EVP_sha256();
        case PasswordFormat::Sha384: return EVP_sha384();
        default: return EVP_sha512();
    }
}

} // namespace

PasswordFormat passwordFormat(const std::string &setting) {
    static const std::pair<const char *, PasswordFormat> names[] = {{"none", PasswordFormat::Plain},
            {"clear", PasswordFormat::Plain}, {"empty", PasswordFormat::Plain}, {"md5", PasswordFormat::Md5},
            {"sha-1", PasswordFormat::Sha1}, {"sha-256", PasswordFormat::Sha256}, {"sha-384", PasswordFormat::Sha384},
            {"sha-512", PasswordFormat::Sha512}, {"bcrypt", PasswordFormat::Bcrypt},
            {"glftpd", PasswordFormat::Glftpd}, {"argon2", PasswordFormat::Argon2}};
    for (const auto &[name, format] : names) {
        if (equalsIgnoreCase(trim(setting), name)) {
            return format;
        }
    }
    logError("'passcrypt' value '" + setting + "' in encryptedbeanuser.conf is not supported, falling back to bcrypt");
    return PasswordFormat::Bcrypt;
}

bool checkPassword(PasswordFormat format, const std::string &stored, const std::string &given) {
    std::string password = trim(given);
    switch (format) {
        case PasswordFormat::Plain:
            return sameText(password, stored);
        case PasswordFormat::Md2:
            logError("MD2 passwords are not supported: set a new one with SITE CHPASS");
            return false;
        case PasswordFormat::Bcrypt: {
            std::string hash = bcrypt(password, stored);
            return !hash.empty() && sameText(hash, stored);
        }
        case PasswordFormat::Glftpd: {
            if (stored.size() != 50 || stored[0] != '$' || stored[9] != '$'
                    || stored.substr(1, 8).find_first_not_of("0123456789abcdefABCDEF") != std::string::npos) {
                return false;
            }
            Bytes salt;
            for (size_t i = 1; i < 9; i += 2) {
                salt += char(std::stoi(stored.substr(i, 2), nullptr, 16));
            }
            std::string expected = stored;
            for (char &c : expected) {
                c = char(tolower(static_cast<unsigned char>(c)));
            }
            return sameText(glftpdHash(password, salt), expected);
        }
        case PasswordFormat::Argon2:
            return checkArgon2(stored, password);
        default:
            return sameText(toHex(digest(digestOf(format), toLatin1(password))), stored);
    }
}

std::string encodePassword(PasswordFormat format, const std::string &password) {
    switch (format) {
        case PasswordFormat::Plain:
        case PasswordFormat::Md2:
            return password;
        case PasswordFormat::Bcrypt:
            if (password.size() > 72) {
                throw std::invalid_argument("Password is too long: at most 72 bytes are allowed");
            }
            return bcrypt(password, "$2a$12$" + encode64(randomBytes(16), BCRYPT_DIGITS));
        case PasswordFormat::Glftpd:
            return glftpdHash(password, randomBytes(4));
        case PasswordFormat::Argon2: {
            Bytes salt = randomBytes(16);
            return "$argon2id$v=19$m=4096,t=3,p=1$" + encode64(salt, BASE64_DIGITS) + "$"
                    + encode64(Argon2().hash(password, salt, 32), BASE64_DIGITS);
        }
        default:
            return toHex(digest(digestOf(format), toLatin1(password)));
    }
}

} // namespace drftpd
