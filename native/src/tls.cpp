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
#include "net.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <fstream>
#include <iterator>
#include <openssl/err.h>
#include <openssl/pem.h>
#include <openssl/pkcs12.h>
#include <openssl/ssl.h>
#include <openssl/x509v3.h>
#include <poll.h>
#include <regex>

namespace drftpd {

std::string opensslError() {
    unsigned long code = ERR_get_error(); // the first one names the cause
    ERR_clear_error();
    std::string text;
    if (code) {
        char buffer[256];
        ERR_error_string_n(code, buffer, sizeof buffer);
        text = buffer;
    }
    return text.empty() ? "unknown TLS error" : text;
}

TlsContext::TlsContext(const std::string &file) : _ctx(SSL_CTX_new(TLS_method())), _file(file) {
    if (!_ctx) {
        throw NetError("Unable to create a TLS context: " + opensslError());
    }
    // An FTP client that just closes its connection ends its upload that way: no error, as with the Java slave
    SSL_CTX_set_options(_ctx, SSL_OP_IGNORE_UNEXPECTED_EOF | SSL_OP_CIPHER_SERVER_PREFERENCE | SSL_OP_NO_RENEGOTIATION
            | SSL_OP_NO_COMPRESSION);
    SSL_CTX_set_mode(_ctx, SSL_MODE_ENABLE_PARTIAL_WRITE | SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER);
    // Nobody resumes a session here: the control connection of the client is with the master. A ticket that the
    // client does not read before it closes would make the kernel reset the connection, and cut the upload short
    SSL_CTX_set_session_cache_mode(_ctx, SSL_SESS_CACHE_OFF);
    SSL_CTX_set_num_tickets(_ctx, 0);
    SSL_CTX_set_options(_ctx, SSL_OP_NO_TICKET);
    SSL_CTX_set_verify(_ctx, SSL_VERIFY_NONE, nullptr); // checkPeer() does it after the handshake
}

TlsContext::~TlsContext() {
    X509_STORE_free(_authorities);
    SSL_CTX_free(_ctx);
}

void TlsContext::setProtocols(const std::vector<std::string> &names) {
    static const std::pair<const char *, uint64_t> known[] = {{"TLSv1", SSL_OP_NO_TLSv1},
            {"TLSv1.1", SSL_OP_NO_TLSv1_1}, {"TLSv1.2", SSL_OP_NO_TLSv1_2}, {"TLSv1.3", SSL_OP_NO_TLSv1_3}};
    uint64_t off = 0;
    bool any = false;
    for (const auto &[name, option] : known) {
        bool on = std::find(names.begin(), names.end(), name) != names.end();
        any = any || on;
        off |= on ? 0 : option;
    }
    for (const std::string &name : names) {
        if (std::none_of(std::begin(known), std::end(known), [&](auto &k) { return name == k.first; })) {
            logWarn("Unsupported TLS protocol in " + _file + ": " + name);
        }
    }
    if (any) {
        SSL_CTX_set_min_proto_version(_ctx, 0);
        SSL_CTX_set_options(_ctx, off);
    } else {
        SSL_CTX_set_min_proto_version(_ctx, TLS1_2_VERSION);
    }
}

/** The names of all cipher suites that can be used, as in the TLS standards and in Java, best first. */
static std::vector<std::string> supportedCiphers() {
    std::vector<std::string> names;
    SSL_CTX *ctx = SSL_CTX_new(TLS_method());
    if (ctx) {
        SSL_CTX_set_cipher_list(ctx, "ALL:!aNULL:!eNULL:!PSK:!SRP");
        STACK_OF(SSL_CIPHER) *all = SSL_CTX_get_ciphers(ctx);
        for (int i = 0; i < sk_SSL_CIPHER_num(all); i++) {
            names.emplace_back(SSL_CIPHER_standard_name(sk_SSL_CIPHER_value(all, i)));
        }
        SSL_CTX_free(ctx);
    }
    return names;
}

void TlsContext::setCiphers(const std::vector<std::string> &names) {
    std::string tls13, older;
    std::vector<std::string> supported = supportedCiphers();
    for (const std::string &name : names) {
        if (std::find(supported.begin(), supported.end(), name) == supported.end()) {
            logWarn("Unsupported cipher suite in " + _file + ": " + name);
            continue;
        }
        const char *opensslName = OPENSSL_cipher_name(name.c_str());
        bool is13 = name.find("_WITH_") == std::string::npos;
        std::string &list = is13 ? tls13 : older;
        list += (list.empty() ? "" : ":") + std::string(is13 ? name.c_str() : opensslName);
    }
    if (tls13.empty() && older.empty()) {
        throw NetError("None of the cipher suites in " + _file + " is supported");
    }
    if (!SSL_CTX_set_ciphersuites(_ctx, tls13.c_str())) {
        throw NetError("Unable to set the TLS 1.3 cipher suites: " + opensslError());
    }
    if (older.empty()) {
        SSL_CTX_set_options(_ctx, SSL_OP_NO_TLSv1 | SSL_OP_NO_TLSv1_1 | SSL_OP_NO_TLSv1_2);
    } else if (!SSL_CTX_set_cipher_list(_ctx, older.c_str())) {
        throw NetError("Unable to set the cipher suites: " + opensslError());
    }
    if (tls13.empty()) {
        SSL_CTX_set_options(_ctx, SSL_OP_NO_TLSv1_3);
    }
}

void TlsContext::loadKeystore(const std::string &path, const std::string &password, const std::string &passwordKey) {
    BIO *in = BIO_new_file(path.c_str(), "rb");
    if (!in) {
        ERR_clear_error();
        throw NetError("Keystore '" + path + "' cannot be opened, run genkey.sh or check the path: "
                + errnoText(errno));
    }
    PKCS12 *store = d2i_PKCS12_bio(in, nullptr);
    BIO_free(in);
    if (!store) {
        ERR_clear_error();
        throw NetError("Keystore '" + path + "' is not a PKCS12 file. Convert an old JKS file with: keytool "
                "-importkeystore -srckeystore " + path + " -destkeystore new.key -deststoretype PKCS12");
    }
    EVP_PKEY *key = nullptr;
    X509 *certificate = nullptr;
    STACK_OF(X509) *chain = nullptr;
    int ok = PKCS12_parse(store, password.c_str(), &key, &certificate, &chain);
    PKCS12_free(store);
    ok = ok && key && certificate && SSL_CTX_use_certificate(_ctx, certificate) && SSL_CTX_use_PrivateKey(_ctx, key)
            && SSL_CTX_check_private_key(_ctx);
    for (int i = 0; ok && i < sk_X509_num(chain); i++) {
        ok = SSL_CTX_add1_chain_cert(_ctx, sk_X509_value(chain, i));
    }
    EVP_PKEY_free(key);
    X509_free(certificate);
    sk_X509_pop_free(chain, X509_free);
    if (!ok) {
        throw NetError("Unable to open keystore '" + path + "', is " + passwordKey + " correct? (" + opensslError()
                + ")");
    }
}

static CertificateValidity validityOf(const X509 *certificate) {
    auto millis = [](const ASN1_TIME *time) {
        tm utc{};
        return ASN1_TIME_to_tm(time, &utc) == 1 ? int64_t(timegm(&utc)) * 1000 : 0;
    };
    return {millis(X509_get0_notBefore(certificate)), millis(X509_get0_notAfter(certificate))};
}

CertificateValidity validityInKeystore(const std::string &path, const std::string &password,
                                       const std::string &passwordKey) {
    TlsContext context("");
    context.loadKeystore(path, password, passwordKey);
    return validityOf(SSL_CTX_get0_certificate(context._ctx));
}

CertificateValidity validityInPem(const std::string &path) {
    BIO *in = BIO_new_file(path.c_str(), "r");
    X509 *certificate = in ? PEM_read_bio_X509(in, nullptr, nullptr, nullptr) : nullptr;
    BIO_free(in);
    if (!certificate) {
        ERR_clear_error();
        throw NetError(path + " is not a PEM file with a certificate");
    }
    CertificateValidity validity = validityOf(certificate);
    X509_free(certificate);
    return validity;
}

void TlsContext::addAuthorities(const std::vector<std::string> &files, const std::string &key) {
    if (!_authorities) {
        _authorities = X509_STORE_new();
        // a certificate in the list is trusted as it is, it does not have to be a CA
        X509_STORE_set_flags(_authorities, X509_V_FLAG_PARTIAL_CHAIN);
    }
    for (size_t i = 0; i < files.size(); i++) {
        std::string file = trim(files[i]), name = key + "." + std::to_string(i + 1);
        BIO *in = BIO_new_file(file.c_str(), "r");
        if (!in) {
            ERR_clear_error();
            throw std::runtime_error(name + " in " + _file + ": cannot read '" + file + "' (" + errnoText(errno) + ")");
        }
        int count = 0;
        while (X509 *certificate = PEM_read_bio_X509(in, nullptr, nullptr, nullptr)) {
            X509_STORE_add_cert(_authorities, certificate);
            X509_free(certificate);
            count++;
        }
        BIO_free(in);
        ERR_clear_error();
        if (!count) {
            throw std::runtime_error(name + " in " + _file + ": '" + file + "' holds no PEM certificate");
        }
    }
}

// ---- data connections ----

static const std::string DATA_MODE = "ssl.data.verification_mode";
static const std::string DATA_PINS = "ssl.data.fingerprint";
static const std::string DATA_CAS = "ssl.data.certificate_authorities";

std::string canonicalFingerprint(const std::string &text) {
    std::string f;
    for (char c : trim(text)) {
        f += char(toupper(static_cast<unsigned char>(c)));
    }
    for (const char *prefix : {"SHA256:", "SHA-256:"}) {
        if (f.rfind(prefix, 0) == 0) {
            f.erase(0, strlen(prefix));
            break;
        }
    }
    std::erase_if(f, [](char c) { return c == ':' || c == ' '; });
    return f.size() == 64 && f.find_first_not_of("0123456789ABCDEF") == std::string::npos ? f : "";
}

struct DataCheck {
    bool on = false;
    std::vector<std::string> pins, authorities;
};

static DataCheck readDataCheck(const Properties &p) {
    size_t pinKeys = 0, caKeys = 0;
    for (const auto &[key, value] : p.all()) {
        if (key.rfind("ssl.data.", 0) != 0 || key == DATA_MODE) {
            continue;
        }
        if (key.rfind(DATA_PINS + ".", 0) == 0) {
            pinKeys++;
        } else if (key.rfind(DATA_CAS + ".", 0) == 0) {
            caKeys++;
        } else {
            throw std::runtime_error("Unknown key " + key + " in " + p.name() + ": the known ssl.data.* keys are "
                    + DATA_MODE + ", " + DATA_PINS + ".N and " + DATA_CAS + ".N (N = 1, 2, ...)");
        }
        if (trim(value).empty()) {
            throw std::runtime_error(key + " in " + p.name() + " is empty");
        }
    }
    DataCheck check;
    std::vector<std::string> pins = p.list(DATA_PINS);
    check.authorities = p.list(DATA_CAS);
    if (pins.size() != pinKeys || check.authorities.size() != caKeys) {
        throw std::runtime_error("The ssl.data.*.N keys in " + p.name() + " must be numbered 1, 2, 3 without gaps");
    }
    const std::string *setting = p.find(DATA_MODE);
    std::string mode = setting ? trim(*setting) : "";
    bool lists = pinKeys + caKeys > 0;
    if (!setting && lists) {
        throw std::runtime_error(DATA_MODE + " is not set in " + p.name() + " but ssl.data.* lists are: set " + DATA_MODE
                + "=certificate to check the certificate of the other site, or remove them");
    }
    if (!setting || equalsIgnoreCase(mode, "none")) {
        if (lists) {
            logWarn(DATA_MODE + "=none in " + p.name() + ": the lists are ignored, the certificate of the other site on "
                    "SSCN / CPSV data connections is not checked");
        }
        return {};
    }
    if (!equalsIgnoreCase(mode, "certificate")) {
        throw std::runtime_error(DATA_MODE + " in " + p.name() + " is '" + mode + "', expected none or certificate");
    }
    if (!lists) {
        throw std::runtime_error(DATA_MODE + "=certificate in " + p.name() + " needs " + DATA_PINS + ".1 or " + DATA_CAS
                + ".1");
    }
    check.on = true;
    for (size_t i = 0; i < pins.size(); i++) {
        std::string pin = canonicalFingerprint(pins[i]);
        if (pin.empty()) {
            throw std::runtime_error(DATA_PINS + "." + std::to_string(i + 1) + " in " + p.name() + " is '" + pins[i]
                    + "', expected a SHA-256 fingerprint (64 hex digits, optionally SHA256: and colons)");
        }
        check.pins.push_back(pin);
    }
    return check;
}

void TlsContext::checkDataSettings(const Properties &p) {
    DataCheck check = readDataCheck(p);
    if (!check.authorities.empty()) {
        std::unique_ptr<TlsContext> context(new TlsContext(p.name()));
        context->addAuthorities(check.authorities, DATA_CAS);
    }
}

void TlsContext::useProtocolsAndCiphers(const Properties &p) {
    std::vector<std::string> protocols = p.list("protocol");
    for (std::string &name : protocols) {
        name = trim(name);
    }
    setProtocols(protocols);

    std::vector<std::string> supported = supportedCiphers(), chosen;
    auto matching = [&](const std::string &key, auto &&use) {
        for (const std::string &pattern : p.list(key)) {
            if (trim(pattern).empty()) {
                continue;
            }
            try {
                std::regex regex(pattern);
                bool found = false;
                for (const std::string &name : supported) {
                    if (std::regex_match(name, regex)) {
                        found = true;
                        use(name);
                    }
                }
                if (!found) {
                    logWarn("No supported cipher suite matches " + key + " " + pattern);
                }
            } catch (const std::regex_error &e) {
                throw std::runtime_error("Invalid pattern in " + key + " of " + p.name() + ": " + pattern);
            }
        }
    };
    matching("cipher.whitelist", [&](const std::string &name) {
        if (std::find(chosen.begin(), chosen.end(), name) == chosen.end()) {
            chosen.push_back(name);
        }
    });
    bool changed = !chosen.empty();
    if (chosen.empty()) {
        chosen = supported;
    }
    matching("cipher.blacklist", [&](const std::string &name) {
        changed = std::erase(chosen, name) > 0 || changed;
    });
    if (changed) {
        setCiphers(chosen);
    }
}

std::shared_ptr<TlsContext> TlsContext::forData(const Properties &p) {
    std::shared_ptr<TlsContext> context(new TlsContext(p.name()));
    context->useProtocolsAndCiphers(p);
    std::string path = trim(p.get("ssl.keystore.path", ""));
    context->loadKeystore(path.empty() ? "config/drftpd.key" : path, p.get("ssl.keystore.password", "drftpd"),
            "ssl.keystore.password");
    DataCheck check = readDataCheck(p);
    context->_check = check.on;
    context->_pins = check.pins;
    if (!check.authorities.empty()) {
        context->addAuthorities(check.authorities, DATA_CAS);
    }
    return context;
}

// ---- the master link ----

std::shared_ptr<TlsContext> TlsContext::forWebServer(const std::string &host) {
    std::shared_ptr<TlsContext> context(new TlsContext(""));
    context->setProtocols({"TLSv1.3", "TLSv1.2"});
    SSL_CTX_clear_options(context->_ctx, SSL_OP_IGNORE_UNEXPECTED_EOF); // an answer that is cut short is an error
    context->_check = true;
    context->_hostToCheck = host;
    context->_authorities = X509_STORE_new();
    X509_STORE_set_default_paths(context->_authorities);
    return context;
}

void TlsContext::loadCertificate(const std::string &path) {
    auto fail = [&](const std::string &why) {
        ERR_clear_error();
        throw NetError("[" + path + "] " + why);
    };
    std::ifstream file(path);
    std::string content((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
    if (content.empty()) {
        fail("cannot be read, or is empty");
    }
    if (content.find("ENCRYPTED") != std::string::npos) {
        fail("has an encrypted private key, write it without a passphrase (openssl option -nodes)");
    }
    if (SSL_CTX_use_certificate_chain_file(_ctx, path.c_str()) != 1) {
        fail("contains no certificate that can be used");
    }
    if (SSL_CTX_use_PrivateKey_file(_ctx, path.c_str(), SSL_FILETYPE_PEM) != 1
            || SSL_CTX_check_private_key(_ctx) != 1) {
        fail("contains no private key that belongs to the first certificate in it");
    }
    X509 *certificate = SSL_CTX_get0_certificate(_ctx);
    if (X509_cmp_current_time(X509_get0_notAfter(certificate)) <= 0) {
        fail("has a certificate that has expired");
    }
    if (X509_cmp_current_time(X509_get0_notBefore(certificate)) >= 0) {
        fail("has a certificate that is not valid yet");
    }
}

std::shared_ptr<TlsContext> TlsContext::forIrc(const Properties &p, const IrcSettings &settings) {
    std::shared_ptr<TlsContext> context(new TlsContext(p.name()));
    context->useProtocolsAndCiphers(p);
    context->_nameToSend = settings.host;
    context->_check = settings.verifies || settings.pin;
    if (settings.pin) {
        context->_pins = {*settings.pin};
    } else if (settings.verifies) {
        context->_hostToCheck = settings.host;
        context->_authorities = X509_STORE_new();
        X509_STORE_set_default_paths(context->_authorities);
        if (!settings.authorities.empty()) {
            context->addAuthorities(settings.authorities, "config/plugins/irc/certs");
        }
    }
    if (!settings.certificate.empty()) {
        context->loadCertificate(settings.certificate);
    }
    return context;
}

void TlsContext::configureLink(const Properties &p, const std::string &prefix, const std::string &defaultMode) {
    auto get = [&](const std::string &key) { return p.get(prefix + key, ""); };
    std::vector<std::string> protocols = p.list(prefix + "supported_protocols");
    setProtocols(protocols.empty() ? std::vector<std::string>{"TLSv1.3", "TLSv1.2"} : protocols);
    std::vector<std::string> ciphers = p.list(prefix + "cipher_suites");
    if (!ciphers.empty()) {
        setCiphers(ciphers);
    }

    std::string mode = get("verification_mode");
    mode = mode.empty() ? defaultMode : mode;
    std::vector<std::string> authorities = p.list(prefix + "certificate_authorities");
    if (equalsIgnoreCase(mode, "full") || equalsIgnoreCase(mode, "certificate")) {
        _check = true;
        if (!get("truststore.path").empty()) {
            throw std::runtime_error(prefix + "truststore.path is not supported: export the certificate as PEM and use "
                    + prefix + "certificate_authorities.1");
        }
        if (!authorities.empty()) {
            addAuthorities(authorities, prefix + "certificate_authorities");
        } else {
            _authorities = X509_STORE_new();
            X509_STORE_set_default_paths(_authorities); // the CAs of the system
        }
    } else if (!equalsIgnoreCase(mode, "none")) {
        throw std::runtime_error(prefix + "verification_mode in " + _file + " is '" + mode
                + "', expected none, certificate or full");
    }

    std::string certificate = get("certificate"), key = get("key"), store = get("keystore.path");
    if (!store.empty() && !certificate.empty()) {
        throw std::runtime_error("cannot specify both [" + prefix + "certificate] and [" + prefix + "keystore.path]");
    }
    if (certificate.empty() != key.empty()) {
        throw std::runtime_error("[" + prefix + "certificate] and [" + prefix + "key] need each other");
    }
    if (!certificate.empty()) {
        std::string passphrase = get("key_passphrase");
        SSL_CTX_set_default_passwd_cb_userdata(_ctx, passphrase.data());
        bool ok = SSL_CTX_use_certificate_chain_file(_ctx, certificate.c_str()) == 1
                && SSL_CTX_use_PrivateKey_file(_ctx, key.c_str(), SSL_FILETYPE_PEM) == 1
                && SSL_CTX_check_private_key(_ctx) == 1;
        SSL_CTX_set_default_passwd_cb_userdata(_ctx, nullptr);
        if (!ok) {
            throw NetError("Unable to load " + prefix + "certificate and " + prefix + "key: " + opensslError());
        }
    } else if (!store.empty()) {
        loadKeystore(store, get("keystore.password"), prefix + "keystore.password");
    }
}

std::shared_ptr<TlsContext> TlsContext::forMasterLink(const Properties &p, const std::string &masterHost) {
    std::shared_ptr<TlsContext> context(new TlsContext(p.name()));
    context->configureLink(p, "master.ssl.", "full");
    if (!context->_check) {
        logWarn("master.ssl.verification_mode is none: the slave does not check the TLS certificate of the master. "
                "See master.ssl.verification_mode in slave.conf.dist to check it");
    } else if (!equalsIgnoreCase(p.get("master.ssl.verification_mode", ""), "certificate")) {
        context->_hostToCheck = masterHost;
    }
    return context;
}

/** For SSL_CTX_set_verify: any certificate will do here, checkPeer() or the caller decides about it. */
static int acceptCertificate(X509_STORE_CTX *, void *) {
    return 1;
}

void TlsContext::askForCertificate(bool required) {
    SSL_CTX_set_verify(_ctx, SSL_VERIFY_PEER | (required ? SSL_VERIFY_FAIL_IF_NO_PEER_CERT : 0), nullptr);
    SSL_CTX_set_cert_verify_callback(_ctx, acceptCertificate, nullptr);
}

std::shared_ptr<TlsContext> TlsContext::forSlaveLinks(const Properties &p) {
    static const std::string key = "slavemanager.ssl.client_authentication";
    std::shared_ptr<TlsContext> context(new TlsContext(p.name()));
    context->configureLink(p, "slavemanager.ssl.", "none");
    if (!SSL_CTX_get0_certificate(context->_ctx)) {
        throw std::runtime_error("slavemanager.ssl.keystore.path or slavemanager.ssl.certificate must be set in "
                + p.name());
    }
    context->_peerIsClient = true;
    std::string auth = p.get(key, "optional");
    if (equalsIgnoreCase(auth, "optional") || equalsIgnoreCase(auth, "required")) {
        context->askForCertificate(context->_check || equalsIgnoreCase(auth, "required"));
    } else if (!equalsIgnoreCase(auth, "none")) {
        throw std::runtime_error(key + " in " + p.name() + " is '" + auth + "', expected none, optional or required");
    } else if (context->_check) {
        throw std::runtime_error("slavemanager.ssl.verification_mode in " + p.name() + " needs certificates, but " + key
                + " is none");
    }
    return context;
}

// ---- use ----

SSL *TlsContext::open(int fd, bool client) const {
    SSL *ssl = SSL_new(_ctx);
    if (!ssl || !SSL_set_fd(ssl, fd)) {
        SSL_free(ssl);
        throw NetError("Unable to create a TLS connection: " + opensslError());
    }
    if (client) {
        SSL_set_connect_state(ssl);
        const std::string &name = _nameToSend.empty() ? _hostToCheck : _nameToSend;
        if (!name.empty() && !Address::parse(name)) {
            SSL_set_tlsext_host_name(ssl, name.c_str());
        }
    } else {
        SSL_set_accept_state(ssl);
    }
    return ssl;
}

static std::string hashOf(X509 *certificate) {
    unsigned char hash[EVP_MAX_MD_SIZE];
    unsigned length = 0;
    X509_digest(certificate, EVP_sha256(), hash, &length);
    std::string text;
    for (unsigned i = 0; i < length; i++) {
        char hex[4];
        snprintf(hex, sizeof hex, "%02X", hash[i]);
        text += hex;
    }
    return text;
}

std::string certificateFingerprint(SSL *ssl) {
    X509 *certificate = SSL_get0_peer_certificate(ssl);
    return certificate ? "SHA256:" + hashOf(certificate) : "";
}

void TlsContext::checkPeer(SSL *ssl, const std::string &peer) const {
    if (!_check) {
        return;
    }
    X509 *certificate = SSL_get0_peer_certificate(ssl);
    if (!certificate) {
        throw CertificateError("TLS connection to " + peer + " refused: the other side sent no certificate");
    }
    std::string actual = hashOf(certificate);
    if (std::find(_pins.begin(), _pins.end(), actual) != _pins.end()) {
        return;
    }
    std::string reason = "it is not one of the pinned certificates";
    if (_authorities) {
        X509_STORE_CTX *check = X509_STORE_CTX_new();
        X509_STORE_CTX_init(check, _authorities, certificate, SSL_get_peer_cert_chain(ssl));
        X509_STORE_CTX_set_purpose(check, _peerIsClient ? X509_PURPOSE_SSL_CLIENT : X509_PURPOSE_SSL_SERVER);
        X509_VERIFY_PARAM *param = X509_STORE_CTX_get0_param(check);
        if (!_hostToCheck.empty()) {
            if (Address::parse(_hostToCheck)) {
                X509_VERIFY_PARAM_set1_ip_asc(param, _hostToCheck.c_str());
            } else {
                X509_VERIFY_PARAM_set1_host(param, _hostToCheck.c_str(), 0);
            }
        }
        bool ok = X509_verify_cert(check) == 1;
        reason = X509_verify_cert_error_string(X509_STORE_CTX_get_error(check));
        X509_STORE_CTX_free(check);
        ERR_clear_error();
        if (ok) {
            return;
        }
    }
    throw CertificateError("TLS connection to " + peer + " refused, certificate SHA256:" + actual + " is not accepted: "
            + reason);
}

bool TlsContext::sharesKeyWithPeer(SSL *ssl) const {
    X509 *own = SSL_CTX_get0_certificate(_ctx), *peer = SSL_get0_peer_certificate(ssl);
    return own && peer && EVP_PKEY_eq(X509_get0_pubkey(own), X509_get0_pubkey(peer)) == 1;
}

// ---- DataStream ----

DataStream::DataStream(Fd fd, std::shared_ptr<TlsContext> tls, bool tlsClient, const std::atomic<bool> &stop)
    : _fd(std::move(fd)), _tls(std::move(tls)), _client(tlsClient), _stop(stop) {
    if (_tls) {
        _ssl = _tls->open(_fd.get(), _client);
    }
}

void DataStream::startTls(std::shared_ptr<TlsContext> tls, bool tlsClient) {
    _tls = std::move(tls);
    _client = tlsClient;
    _ssl = _tls->open(_fd.get(), _client);
}

DataStream::~DataStream() {
    SSL_free(_ssl);
}

void DataStream::handshake(int timeoutMillis) {
    if (!_ssl) {
        return;
    }
    auto end = Clock::now() + std::chrono::milliseconds(timeoutMillis);
    for (;;) {
        ERR_clear_error();
        int rc = SSL_do_handshake(_ssl);
        if (rc == 1) {
            break;
        }
        int error = SSL_get_error(_ssl, rc);
        if (error != SSL_ERROR_WANT_READ && error != SSL_ERROR_WANT_WRITE) {
            throw NetError("TLS handshake failed: " + (error == SSL_ERROR_SYSCALL && errno ? errnoText(errno)
                    : opensslError()));
        }
        waitFor(_fd.get(), error == SSL_ERROR_WANT_READ ? POLLIN : POLLOUT, 100);
        if (_stop) {
            throw NetError("Transfer was aborted");
        }
        if (Clock::now() >= end) {
            throw NetError("TLS handshake timed out");
        }
    }
    if (_client) {
        try {
            _tls->checkPeer(_ssl, peer().text());
        } catch (const NetError &e) {
            logWarn(e.what());
            throw;
        }
    }
}

long DataStream::read(char *buffer, size_t size, int timeoutMillis) {
    for (int attempt = 0; attempt < 2; attempt++) {
        short events = POLLIN;
        if (_ssl) {
            // several records at once: a record holds at most 16 KB
            size_t done = 0;
            for (;;) {
                size_t n = 0;
                ERR_clear_error();
                int rc = SSL_read_ex(_ssl, buffer + done, size - done, &n);
                if (rc == 1) {
                    done += n;
                    if (done < size) {
                        continue;
                    }
                    return long(done);
                }
                int error = SSL_get_error(_ssl, rc);
                if (done && (error == SSL_ERROR_WANT_READ || error == SSL_ERROR_WANT_WRITE
                             || error == SSL_ERROR_ZERO_RETURN)) {
                    return long(done); // the end of the stream is found again by the next call
                }
                if (error == SSL_ERROR_ZERO_RETURN) {
                    return 0;
                }
                if (error != SSL_ERROR_WANT_READ && error != SSL_ERROR_WANT_WRITE) {
                    throw NetError(error == SSL_ERROR_SYSCALL && errno ? errnoText(errno) : opensslError());
                }
                events = error == SSL_ERROR_WANT_WRITE ? POLLOUT : POLLIN;
                break;
            }
        } else {
            ssize_t n = recv(_fd.get(), buffer, size, 0);
            if (n >= 0) {
                return n;
            }
            if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                throw NetError(errnoText(errno));
            }
        }
        if (attempt == 0 && !waitFor(_fd.get(), events, timeoutMillis)) {
            break;
        }
    }
    return -1;
}

size_t DataStream::write(const char *data, size_t size, int timeoutMillis) {
    for (int attempt = 0; attempt < 2; attempt++) {
        short events = POLLOUT;
        if (_ssl) {
            size_t n = 0;
            ERR_clear_error();
            int rc = SSL_write_ex(_ssl, data, size, &n);
            if (rc == 1) {
                return n;
            }
            int error = SSL_get_error(_ssl, rc);
            if (error != SSL_ERROR_WANT_READ && error != SSL_ERROR_WANT_WRITE) {
                throw NetError(error == SSL_ERROR_SYSCALL && errno ? errnoText(errno) : opensslError());
            }
            events = error == SSL_ERROR_WANT_READ ? POLLIN : POLLOUT;
        } else {
            ssize_t n = send(_fd.get(), data, size, 0);
            if (n >= 0) {
                return size_t(n);
            }
            if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                throw NetError(errnoText(errno));
            }
        }
        if (attempt == 0 && !waitFor(_fd.get(), events, timeoutMillis)) {
            break;
        }
    }
    return 0;
}

void DataStream::finish() {
    if (_ssl) {
        ERR_clear_error();
        while (SSL_shutdown(_ssl) < 0 && !_stop) { // sends close_notify
            if (SSL_get_error(_ssl, -1) != SSL_ERROR_WANT_WRITE || !waitFor(_fd.get(), POLLOUT, 1000)) {
                break;
            }
        }
        ERR_clear_error();
    }
    shutdown(_fd.get(), SHUT_WR);
    // Closing with unread data resets the connection, and the other side may lose the end of the file
    char rest[4096];
    auto end = Clock::now() + std::chrono::seconds(1);
    while (!_stop && Clock::now() < end) {
        ssize_t n = recv(_fd.get(), rest, sizeof rest, 0);
        if (n == 0 || (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK)) {
            break;
        }
        if (n < 0) {
            waitFor(_fd.get(), POLLIN, 100);
        }
    }
}

std::string DataStream::tlsText() const {
    if (!_ssl) {
        return "";
    }
    return std::string(" SSL: Protocol=") + SSL_get_version(_ssl) + " Cipher="
            + SSL_CIPHER_standard_name(SSL_get_current_cipher(_ssl));
}

} // namespace drftpd
