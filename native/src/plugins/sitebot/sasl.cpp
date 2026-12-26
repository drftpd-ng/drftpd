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
#include "sasl.h"

#include "net.h"
#include "fish.h"

#include <algorithm>
#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/hmac.h>
#include <openssl/rand.h>

#include <utility>

namespace drftpd {

namespace {

constexpr size_t CHUNK = 400;

std::string upperCase(std::string text) {
    std::transform(text.begin(), text.end(), text.begin(), [](char c) { return c >= 'a' && c <= 'z' ? c - 32 : c; });
    return text;
}

/** The value of a capability, which is often empty; nothing when it is not in the list. */
std::optional<std::string> capability(const std::string &list, const std::string &name) {
    for (const std::string &item : split(list, ' ')) {
        size_t equals = std::min(item.find('='), item.size());
        if (equalsIgnoreCase(item.substr(0, equals), name)) {
            return item.substr(std::min(equals + 1, item.size()));
        }
    }
    return std::nullopt;
}

} // namespace

IrcLine::IrcLine(const std::string &line) {
    size_t pos = 0;
    auto next = [&] {
        pos = std::min(line.find_first_not_of(' ', pos), line.size());
        size_t end = std::min(line.find(' ', pos), line.size());
        std::string word = line.substr(pos, end - pos);
        pos = end;
        return word;
    };
    std::string word = next();
    if (word.starts_with("@")) { // tags
        word = next();
    }
    if (word.starts_with(":")) {
        source = word.substr(1);
        size_t exclamation = source.find('!'), at = source.find('@');
        if (exclamation != std::string::npos && at != std::string::npos && exclamation > 0 && exclamation < at) {
            nick = source.substr(0, exclamation);
            login = source.substr(exclamation + 1, at - exclamation - 1);
            host = source.substr(at + 1);
        } else {
            nick = source;
        }
        word = next();
    }
    command = upperCase(word);
    while ((pos = line.find_first_not_of(' ', pos)) != std::string::npos) {
        if (line[pos] == ':') {
            params.push_back(line.substr(pos + 1));
            break;
        }
        params.push_back(next());
    }
}

const std::string &IrcLine::param(size_t index) const {
    static const std::string none;
    return index < params.size() ? params[index] : none;
}

static const std::pair<SaslMechanism, const char *> MECHANISMS[] = {
        {SaslMechanism::Plain, "PLAIN"}, {SaslMechanism::External, "EXTERNAL"},
        {SaslMechanism::ScramSha256, "SCRAM-SHA-256"}, {SaslMechanism::ScramSha512, "SCRAM-SHA-512"}};

std::string nameOf(SaslMechanism mechanism) {
    return MECHANISMS[size_t(mechanism)].second;
}

std::optional<SaslMechanism> saslMechanismNamed(const std::string &name) {
    for (const auto &[mechanism, text] : MECHANISMS) {
        if (equalsIgnoreCase(trim(name), text)) {
            return mechanism;
        }
    }
    return std::nullopt;
}

bool isScram(SaslMechanism mechanism) {
    return mechanism == SaslMechanism::ScramSha256 || mechanism == SaslMechanism::ScramSha512;
}

// ---- SCRAM ----

Scram::Scram(SaslMechanism mechanism, const std::string &user, std::string password, std::string nonce)
    : _is512(mechanism == SaslMechanism::ScramSha512), _password(std::move(password)), _nonce(std::move(nonce)),
      _first("n=" + replaced(replaced(user, "=", "=3D"), ",", "=2C") + ",r=" + _nonce) {}

bool Scram::supports(const std::string &text) {
    return std::all_of(text.begin(), text.end(), [](char c) { return c >= 0x20 && c < 0x7F; });
}

std::string Scram::newNonce() {
    unsigned char bytes[24];
    if (RAND_bytes(bytes, sizeof bytes) != 1) {
        throw std::runtime_error("No random numbers: " + opensslError());
    }
    return base64({reinterpret_cast<char *>(bytes), sizeof bytes});
}

std::string Scram::hmac(const std::string &key, const std::string &text) const {
    unsigned char result[EVP_MAX_MD_SIZE];
    unsigned length = 0;
    if (!HMAC(_is512 ? EVP_sha512() : EVP_sha256(), key.data(), int(key.size()),
              reinterpret_cast<const unsigned char *>(text.data()), text.size(), result, &length)) {
        throw std::runtime_error("HMAC failed: " + opensslError());
    }
    return {reinterpret_cast<char *>(result), length};
}

std::string Scram::final(const std::string &challenge) {
    std::vector<std::string> fields = split(challenge, ',');
    if (fields.size() < 3 || !fields[0].starts_with("r=") || !fields[1].starts_with("s=")
            || !fields[2].starts_with("i=")) {
        throw std::runtime_error("malformed SCRAM challenge");
    }
    const std::string nonce = fields[0].substr(2);
    if (!nonce.starts_with(_nonce) || nonce.size() == _nonce.size()
            || !std::all_of(nonce.begin(), nonce.end(), [](char c) { return c > 0x20 && c < 0x7F; })) {
        throw std::runtime_error("the nonce of the server does not extend ours");
    }
    std::optional<std::string> salt = fromBase64(fields[1].substr(2));
    if (!salt || salt->empty()) {
        throw std::runtime_error("the salt of the server is invalid");
    }
    int64_t iterations = 0;
    try {
        iterations = parseLong(fields[2].substr(2));
    } catch (const std::invalid_argument &) {
    }
    if (fields[2][2] == '0' || fields[2][2] == '+' || iterations < LEAST_ITERATIONS || iterations > MOST_ITERATIONS) {
        throw std::runtime_error("the iteration count of the server is not between "
                + std::to_string(LEAST_ITERATIONS) + " and " + std::to_string(MOST_ITERATIONS));
    }
    const EVP_MD *hash = _is512 ? EVP_sha512() : EVP_sha256();
    std::string salted(size_t(EVP_MD_get_size(hash)), '\0');
    if (!PKCS5_PBKDF2_HMAC(_password.data(), int(_password.size()), reinterpret_cast<const unsigned char *>(salt->data()),
                           int(salt->size()), int(iterations), hash, int(salted.size()),
                           reinterpret_cast<unsigned char *>(salted.data()))) {
        throw std::runtime_error("PBKDF2 failed: " + opensslError());
    }
    const std::string withoutProof = "c=" + base64("n,,") + ",r=" + nonce;
    const std::string message = _first + "," + challenge + "," + withoutProof;
    const std::string clientKey = hmac(salted, "Client Key");
    unsigned char storedKey[EVP_MAX_MD_SIZE];
    unsigned length = 0;
    EVP_Digest(clientKey.data(), clientKey.size(), storedKey, &length, hash, nullptr);
    std::string proof = hmac({reinterpret_cast<char *>(storedKey), length}, message);
    for (size_t i = 0; i < proof.size(); i++) {
        proof[i] = char(proof[i] ^ clientKey[i]);
    }
    _serverSignature = hmac(hmac(salted, "Server Key"), message);
    return withoutProof + ",p=" + base64(proof);
}

void Scram::verify(const std::string &result) const {
    const std::string field = split(result, ',')[0];
    if (field.starts_with("e=")) {
        throw std::runtime_error("the server refused the login: " + field.substr(2, 64));
    }
    std::optional<std::string> signature = field.starts_with("v=") ? fromBase64(field.substr(2)) : std::nullopt;
    if (_serverSignature.empty() || !signature) {
        throw std::runtime_error("malformed SCRAM result");
    }
    if (signature->size() != _serverSignature.size()
            || CRYPTO_memcmp(signature->data(), _serverSignature.data(), signature->size()) != 0) {
        throw std::runtime_error("the signature of the server is wrong, it does not know the password");
    }
}

// ---- the login ----

Sasl::Sasl(SaslMechanism mechanism, std::string user, std::string password, bool isRequired)
    : _mechanism(mechanism), _user(std::move(user)), _password(std::move(password)), _isRequired(isRequired) {}

Sasl::Lines Sasl::start() {
    return {"CAP LS 302"};
}

Sasl::Lines Sasl::timedOut() {
    return isPending() ? fail("SASL timed out after " + std::to_string(TIMEOUT_MILLIS / 1000) + " seconds") : Lines();
}

void Sasl::giveUp(const std::string &problem) {
    _problem = problem;
    _state = Aborted;
}

Sasl::Lines Sasl::fail(const std::string &problem, bool endsCapabilities) {
    _problem = problem;
    _state = _isRequired ? Aborted : Failed;
    return endsCapabilities && !_isRequired ? Lines{"CAP END"} : Lines();
}

/** Also tells the server that the exchange is over. */
Sasl::Lines Sasl::failExchange(const std::string &problem) {
    Lines lines = fail(problem);
    if (!_isRequired) {
        lines.insert(lines.begin(), "AUTHENTICATE *");
    }
    return lines;
}

Sasl::Lines Sasl::succeed(const std::string &code) {
    if (isScram(_mechanism) && _state != Result) {
        return failExchange("the server reported a successful login (" + code
                + ") without proving that it knows the password");
    }
    _state = Succeeded;
    return {"CAP END"};
}

std::optional<Sasl::Lines> Sasl::handle(const IrcLine &line) {
    if (!isPending()) {
        return line.command == "AUTHENTICATE" ? std::optional(Lines()) : std::nullopt;
    }
    const std::string &code = line.command;
    if (code == "CAP") {
        return handleCapabilities(line);
    } else if (code == "AUTHENTICATE") {
        return handleData(line.param(0));
    } else if (code == "001") {
        fail("the server let the bot in without a word about capabilities", false);
    } else if (code == "421" || code == "451") {
        if (_state == Capabilities || equalsIgnoreCase(line.param(1), "CAP")) {
            fail("the server does not know capabilities (" + code + ")", false);
            return Lines();
        }
    } else if (code == "410") {
        return fail("the server rejected the CAP command (410)");
    } else if (code == "900" || code == "901" || code == "908") {
        return Lines();
    } else if (code == "903") {
        return _state == Request || _state == Capabilities ? Lines() : succeed(code);
    } else if (code == "907") {
        return succeed(code);
    } else if (code == "902" || code == "904" || code == "905" || code == "906") {
        return fail("the login failed (" + code + ": " + line.last() + ")");
    }
    return std::nullopt;
}

Sasl::Lines Sasl::handleCapabilities(const IrcLine &line) {
    const std::string what = upperCase(line.param(1)), list = line.params.size() >= 3 ? line.last() : "";
    if (what == "LS" && _state == Capabilities) {
        _offered += " " + list;
        if (line.params.size() >= 4 && line.param(2) == "*") {
            return {}; // there is more
        }
        std::optional<std::string> mechanisms = capability(_offered, "sasl");
        if (!mechanisms) {
            return fail("the server does not offer SASL");
        }
        std::vector<std::string> names = split(*mechanisms, ',');
        if (!mechanisms->empty() && std::none_of(names.begin(), names.end(), [this](const std::string &name) {
                return equalsIgnoreCase(trim(name), nameOf(_mechanism));
            })) {
            return fail("the server does not offer " + nameOf(_mechanism) + " (only " + *mechanisms + ")");
        }
        _state = Request;
        return {"CAP REQ :sasl"};
    }
    if (what == "ACK" && _state == Request) {
        if (!capability(list, "sasl")) {
            return fail("the server did not acknowledge the sasl capability");
        }
        _state = Mechanism;
        return {"AUTHENTICATE " + nameOf(_mechanism)};
    }
    return what == "NAK" && _state == Request ? fail("the server refused the sasl capability") : Lines();
}

/** In lines of 400 characters; a shorter one ends it. */
Sasl::Lines Sasl::answer(const std::string &data) const {
    const std::string encoded = base64(data);
    Lines lines;
    for (size_t pos = 0; pos < encoded.size(); pos += CHUNK) {
        lines.push_back("AUTHENTICATE " + encoded.substr(pos, CHUNK));
    }
    if (encoded.size() % CHUNK == 0) {
        lines.push_back("AUTHENTICATE +");
    }
    return lines;
}

Sasl::Lines Sasl::handleData(const std::string &chunk) {
    if (_state == Mechanism) {
        if (chunk != "+") {
            return failExchange("unexpected answer to AUTHENTICATE " + nameOf(_mechanism));
        }
        if (isScram(_mechanism)) {
            _state = Challenge;
            _scram = std::make_unique<Scram>(_mechanism, _user, _password);
            return answer(_scram->first());
        }
        _state = Result;
        using namespace std::string_literals;
        return answer(_mechanism == SaslMechanism::External ? _user : "\0"s + _user + "\0"s + _password);
    }
    if (_state != Challenge && _state != Signature) {
        return {};
    }
    if (chunk.size() > CHUNK || _received.size() + chunk.size() > 4096) {
        return failExchange("the SCRAM message of the server is too long");
    }
    if (chunk != "+") {
        _received += chunk;
        if (chunk.size() == CHUNK) {
            return {};
        }
    }
    std::optional<std::string> message = fromBase64(std::exchange(_received, ""));
    try {
        if (!message) {
            throw std::runtime_error("invalid base64");
        }
        if (_state == Challenge) {
            Lines lines = answer(_scram->final(*message));
            _state = Signature;
            return lines;
        }
        _scram->verify(*message);
        _state = Result;
        return {"AUTHENTICATE +"};
    } catch (const std::runtime_error &e) {
        return failExchange(nameOf(_mechanism) + " failed: " + e.what());
    }
}

} // namespace drftpd
