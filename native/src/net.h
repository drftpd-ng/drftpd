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
#include <atomic>
#include <memory>
#include <netinet/in.h>
#include <optional>
#include <stdexcept>
#include <string>
#include <sys/socket.h>
#include <vector>

typedef struct ssl_st SSL;
typedef struct ssl_ctx_st SSL_CTX;
typedef struct x509_store_st X509_STORE;

namespace drftpd {

/** "SHA256:" and 64 hex digits for the certificate of the other side, empty without one. */
std::string certificateFingerprint(SSL *ssl);

struct NetError : std::runtime_error {
    using std::runtime_error::runtime_error;
};

/** The certificate of the other side is not one to trust. */
struct CertificateError : NetError {
    using NetError::NetError;
};

/** An IPv4 or IPv6 address. An IPv4 address mapped into IPv6 (::ffff:a.b.c.d) is always held as IPv4, as in Java. */
class Address {
public:
    static std::optional<Address> parse(const std::string &literal);
    static Address resolve(const std::string &hostOrLiteral); // IPv4 first; throws NetError
    static std::vector<Address> resolveAll(const std::string &hostOrLiteral);
    static Address of(const sockaddr_storage &sa);
    static Address peerOf(int fd);
    static Address localOf(int fd);

    bool isV6() const { return _v6; }
    int family() const { return _v6 ? AF_INET6 : AF_INET; }
    bool isWildcard() const;
    bool operator==(const Address &o) const { return _v6 == o._v6 && _bytes == o._bytes; }
    std::string text() const;     // the short form, 2001:db8::1
    std::string longText() const; // eight groups, as Java's getHostAddress()
    std::string hostName() const; // reverse lookup, checked with a forward one; empty when there is none
    bool inNetwork(const std::string &range) const; // address/prefix length
    socklen_t toSockaddr(sockaddr_storage &sa, uint16_t port) const;

private:
    bool _v6 = false;
    std::array<uint8_t, 16> _bytes{};
};

/** The addresses of bind.ip, bind.master.ip or bind.data.ip. */
class BindAddresses {
public:
    static BindAddresses resolve(const Properties &p, const std::string &key);
    static BindAddresses resolveRole(const Properties &p, const std::string &key, const BindAddresses &fallback);

    const std::string &key() const { return _key; }
    bool isAllInterfaces() const { return _addresses.empty(); }
    bool isList() const { return _list; }
    const std::vector<Address> &addresses() const { return _addresses; }
    std::string text() const;
    std::optional<Address> first() const;
    /** The first address that serves AF_INET or AF_INET6, nothing for all interfaces. Throws NetError without one. */
    std::optional<Address> forFamily(int family) const;
    void checkBindable() const;

private:
    std::string _key;
    bool _list = false;
    std::vector<Address> _addresses;
};

/** Whether a "ident@host" mask with *, ? and [...], or a network range, covers the address. */
bool hostMaskMatches(const std::string &mask, const Address &address);
/** Glob match of the whole text. */
bool globMatches(std::string_view pattern, std::string_view text, bool ignoreCase);

class Fd {
public:
    explicit Fd(int fd = -1) : _fd(fd) {}
    Fd(Fd &&o) noexcept : _fd(o.release()) {}
    Fd &operator=(Fd &&o) noexcept {
        if (this != &o) {
            reset(o.release());
        }
        return *this;
    }
    ~Fd() { reset(); }
    int get() const { return _fd; }
    int release() {
        int fd = _fd;
        _fd = -1;
        return fd;
    }
    void reset(int fd = -1);
    explicit operator bool() const { return _fd >= 0; }

private:
    int _fd;
};

/** Listens on a free port of the range, or on any port for 0-0. */
Fd listenInRange(int minPort, int maxPort, int bufferSize, const std::optional<Address> &bind, uint16_t &port);
Fd connectTo(const Address &to, uint16_t port, const std::optional<Address> &bind, int bufferSize, int timeoutMillis,
             const std::atomic<bool> &stop);
/** Waits for one connection. */
Fd acceptOne(int listener, int timeoutMillis, const std::atomic<bool> &stop);
/** poll() for one descriptor; false when nothing happened in time. */
bool waitFor(int fd, short events, int timeoutMillis);

/** In milliseconds since 1970. */
struct CertificateValidity {
    int64_t from, until;
};
/** Of the certificate that a PKCS12 file has for its key. Throws NetError, which names the key of the password. */
CertificateValidity validityInKeystore(const std::string &path, const std::string &password, const std::string &passwordKey);
/** Of the first certificate in a PEM file. Throws NetError. */
CertificateValidity validityInPem(const std::string &path);

/** TLS settings and key of the data connections (ssl.*, protocol.N, cipher.*) or of the master link (master.ssl.*). */
class TlsContext {
public:
    static std::shared_ptr<TlsContext> forData(const Properties &p);
    static std::shared_ptr<TlsContext> forMasterLink(const Properties &p, const std::string &masterHost);
    static std::shared_ptr<TlsContext> forSlaveLinks(const Properties &p); // slavemanager.ssl.*, on the master
    static std::shared_ptr<TlsContext> forWebServer(const std::string &host); // checked with the CAs of the system
    /** For the connection to an IRC server. */
    struct IrcSettings {
        std::string host;
        bool verifies = true;                 // for this host, with the CAs of the system
        std::vector<std::string> authorities; // files with more certificates to trust
        std::optional<std::string> pin;       // the only certificate to trust then; none at all when it is not valid
        std::string certificate;              // a PEM file with the key, to log in with
    };
    /** With the protocol.N and cipher.* settings of master.conf. */
    static std::shared_ptr<TlsContext> forIrc(const Properties &p, const IrcSettings &settings);
    /** Checks the ssl.data.* keys; throws when one is wrong. */
    static void checkDataSettings(const Properties &p);
    ~TlsContext();

    SSL *open(int fd, bool client) const; // the caller frees it
    /** After a handshake as TLS client: throws CertificateError when the certificate of the other side is not accepted. */
    void checkPeer(SSL *ssl, const std::string &peer) const;
    bool sharesKeyWithPeer(SSL *ssl) const;
    bool checksPeer() const { return _check; }
    /** Asks TLS clients for a certificate. Which one it is does not matter to the handshake. */
    void askForCertificate(bool required);

private:
    friend CertificateValidity validityInKeystore(const std::string &, const std::string &, const std::string &);
    explicit TlsContext(const std::string &file);
    void configureLink(const Properties &p, const std::string &prefix, const std::string &defaultMode);
    void useProtocolsAndCiphers(const Properties &p); // protocol.N and cipher.*
    void setProtocols(const std::vector<std::string> &names);
    void setCiphers(const std::vector<std::string> &standardNames);
    void loadKeystore(const std::string &path, const std::string &password, const std::string &passwordKey);
    void loadCertificate(const std::string &path); // of a client, with its key
    void addAuthorities(const std::vector<std::string> &files, const std::string &key);

    SSL_CTX *_ctx;
    X509_STORE *_authorities = nullptr;
    std::string _file; // the .conf file, for error texts
    bool _check = false, _peerIsClient = false;
    std::vector<std::string> _pins;
    std::string _hostToCheck, _nameToSend;
};

/** An open data connection, with or without TLS. One thread uses it; stop makes its calls end early. */
class DataStream {
public:
    DataStream(Fd fd, std::shared_ptr<TlsContext> tls, bool tlsClient, const std::atomic<bool> &stop);
    ~DataStream();
    DataStream(const DataStream &) = delete;

    /** For AUTH TLS: what follows is encrypted, starting with a handshake(). */
    void startTls(std::shared_ptr<TlsContext> tls, bool tlsClient);
    void handshake(int timeoutMillis);
    /** Bytes read, 0 at the end of the stream, -1 when nothing came in time. */
    long read(char *buffer, size_t size, int timeoutMillis);
    /** Bytes written, 0 when nothing could be written in time: call it again with the same data then. */
    size_t write(const char *data, size_t size, int timeoutMillis);
    /** After a complete transfer: ends the stream, and lets the other side read all of it. */
    void finish();
    std::string tlsText() const;
    Address peer() const { return Address::peerOf(_fd.get()); }
    int fd() const { return _fd.get(); }
    bool isEncrypted() const { return _ssl; }
    std::string peerFingerprint() const { return _ssl ? certificateFingerprint(_ssl) : ""; }

private:
    Fd _fd;
    std::shared_ptr<TlsContext> _tls;
    bool _client;
    SSL *_ssl = nullptr;
    const std::atomic<bool> &_stop;
};

std::string opensslError();
/** 64 hex digits in upper case, or empty when the text is not a SHA-256 fingerprint. */
std::string canonicalFingerprint(const std::string &text);

} // namespace drftpd
