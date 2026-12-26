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
/**
 * A whole site: starts drftpd-master and drftpd-slave with the configuration that DrFTPD ships and the example plugin,
 * and uses it through FTP. Both write to a temporary directory.
 */
#include "check.h"

#include <arpa/inet.h>
#include <csignal>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <map>
#include <memory>
#include <netinet/in.h>
#include <openssl/evp.h>
#include <openssl/pkcs12.h>
#include <openssl/ssl.h>
#include <zlib.h>
#include <openssl/x509.h>
#include <regex>
#include <stdexcept>
#include <sys/socket.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <vector>

namespace fs = std::filesystem;

namespace {

/** The password of the keystores in the configuration. */
constexpr const char *PASSWORD = "drftpd";

void writeKeystore(const std::string &path) {
    EVP_PKEY *key = EVP_EC_gen("P-256");
    X509 *certificate = X509_new();
    ASN1_INTEGER_set(X509_get_serialNumber(certificate), 1);
    X509_gmtime_adj(X509_getm_notBefore(certificate), -3600);
    X509_gmtime_adj(X509_getm_notAfter(certificate), 86400);
    X509_set_pubkey(certificate, key);
    X509_NAME *name = X509_get_subject_name(certificate);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, reinterpret_cast<const unsigned char *>("test"), -1, -1, 0);
    X509_set_issuer_name(certificate, name);
    X509_sign(certificate, key, EVP_sha256());
    PKCS12 *store = PKCS12_create(PASSWORD, "drftpd", key, certificate, nullptr, 0, 0, 0, 0, 0);
    FILE *file = fopen(path.c_str(), "wb");
    if (!store || !file || !i2d_PKCS12_fp(file, store)) {
        throw std::runtime_error("no keystore");
    }
    fclose(file);
    PKCS12_free(store);
    X509_free(certificate);
    EVP_PKEY_free(key);
}

/** The value of keys in a copy of a .dist file; new ones go to the end. */
void configure(const fs::path &dist, const fs::path &to, std::map<std::string, std::string> values) {
    std::ifstream in(dist);
    std::ofstream out(to);
    for (std::string line; std::getline(in, line);) {
        auto value = values.find(line.substr(0, line.find('=')));
        if (value != values.end()) {
            line = value->first + "=" + value->second;
            values.erase(value);
        }
        out << line << "\n";
    }
    for (const auto &[key, value] : values) {
        out << key << "=" << value << "\n";
    }
}

void write(const fs::path &path, const std::string &text) {
    std::ofstream(path) << text;
}

std::string read(const fs::path &path) {
    std::ifstream in(path);
    return {std::istreambuf_iterator<char>(in), {}};
}

int freePort() {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    socklen_t length = sizeof address;
    bind(fd, reinterpret_cast<sockaddr *>(&address), length);
    getsockname(fd, reinterpret_cast<sockaddr *>(&address), &length);
    close(fd);
    return ntohs(address.sin_port);
}

template <typename Condition>
bool waitFor(Condition condition, int times = 600) {
    for (int i = 0; i < times; i++) {
        if (condition()) {
            return true;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    return false;
}

class Program {
public:
    Program(const std::string &file, const fs::path &directory) : _directory(directory) {
        _pid = fork();
        if (_pid == 0) {
            int out = open((directory / "out.txt").c_str(), O_WRONLY | O_CREAT | O_APPEND, 0600);
            dup2(out, 1);
            dup2(out, 2);
            if (chdir(directory.c_str()) == 0) {
                execl(file.c_str(), file.c_str(), static_cast<char *>(nullptr));
            }
            _exit(127);
        }
    }

    ~Program() {
        if (_pid > 0) {
            kill(_pid, SIGKILL);
            waitpid(_pid, nullptr, 0);
        }
    }

    /** The exit status, or -1 when it did not end by itself. */
    int end(int signal) {
        kill(_pid, signal);
        int status = 0;
        if (!waitFor([&] { return waitpid(_pid, &status, WNOHANG) == _pid; })) {
            return -1;
        }
        _pid = 0;
        return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
    }

    std::string output() const { return read(_directory / "out.txt"); }

private:
    fs::path _directory;
    pid_t _pid;
};

/** A socket, with TLS or without. */
class Connection {
public:
    explicit Connection(int port) : _fd(socket(AF_INET, SOCK_STREAM, 0)) {
        timeval timeout{30, 0};
        setsockopt(_fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout);
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        address.sin_port = htons(port);
        if (connect(_fd, reinterpret_cast<sockaddr *>(&address), sizeof address) != 0) {
            close(_fd);
            throw std::runtime_error("cannot connect");
        }
    }

    ~Connection() {
        if (_ssl) {
            SSL_shutdown(_ssl);
            SSL_free(_ssl);
        }
        close(_fd);
    }

    void startTls() {
        static SSL_CTX *context = SSL_CTX_new(TLS_client_method());
        _ssl = SSL_new(context);
        SSL_set_fd(_ssl, _fd);
        if (SSL_connect(_ssl) != 1) {
            throw std::runtime_error("no TLS");
        }
    }

    void send(const std::string &data) {
        for (size_t done = 0; done < data.size();) {
            long n = _ssl ? SSL_write(_ssl, data.data() + done, static_cast<int>(data.size() - done))
                          : ::send(_fd, data.data() + done, data.size() - done, MSG_NOSIGNAL);
            if (n <= 0) {
                throw std::runtime_error("cannot send");
            }
            done += static_cast<size_t>(n);
        }
    }

    /** Empty at the end. */
    std::string receive() {
        char buffer[16384];
        long n = _ssl ? SSL_read(_ssl, buffer, sizeof buffer) : recv(_fd, buffer, sizeof buffer, 0);
        return {buffer, n > 0 ? static_cast<size_t>(n) : 0};
    }

private:
    int _fd;
    SSL *_ssl = nullptr;
};

class Client {
public:
    explicit Client(int port) : _control(port) { reply(); }

    /** The whole reply, with \n between the lines. */
    std::string reply() {
        std::string result;
        while (true) {
            size_t end;
            while ((end = _received.find("\r\n")) == std::string::npos) {
                std::string more = _control.receive();
                if (more.empty()) {
                    return result; // closed
                }
                _received += more;
            }
            std::string line = _received.substr(0, end);
            _received.erase(0, end + 2);
            result += (result.empty() ? "" : "\n") + line;
            if (line.size() >= 4 && isdigit(static_cast<unsigned char>(line[0])) && line[3] == ' ') {
                return result;
            }
        }
    }

    std::string command(const std::string &line) {
        _control.send(line + "\r\n");
        return reply();
    }

    void secure() {
        command("AUTH TLS");
        _control.startTls();
    }

    std::string protect(bool on) {
        _tls = on;
        return command(on ? "PROT P" : "PROT C");
    }

    bool login(const std::string &user, const std::string &password) {
        command("USER " + user);
        if (!command("PASS " + password).starts_with("230")) {
            return false;
        }
        command("PBSZ 0");
        protect(true);
        return true;
    }

    /** The last reply. Uploads the data, or puts there what came. */
    std::string transfer(const std::string &line, std::string &data, bool upload, const std::string &before = "",
                         bool stalls = false) {
        std::string pret = command("PRET " + line); // only then does the master know the slave for PASV
        if (!pret.starts_with("200")) {
            return pret;
        }
        std::string passive = command("PASV");
        int host[4], high, low;
        if (sscanf(passive.c_str(), "227 %*[^(](%d,%d,%d,%d,%d,%d)", &host[0], &host[1], &host[2], &host[3], &high,
                    &low) != 6) {
            return passive;
        }
        auto connection = std::make_unique<Connection>(high * 256 + low);
        if (!before.empty()) {
            command(before);
        }
        std::string answer = command(line);
        if (!answer.starts_with("150")) {
            return answer;
        }
        if (_tls) {
            connection->startTls();
        }
        if (upload) {
            connection->send(data);
            if (stalls) { // the connection stays open
                return reply();
            }
        } else {
            data.clear();
            for (std::string part; !(part = connection->receive()).empty();) {
                data += part;
            }
        }
        connection.reset();
        return reply();
    }

private:
    Connection _control;
    std::string _received;
    bool _tls = false; // for the data connections
};

bool contains(const std::string &text, const std::string &part) {
    return text.find(part) != std::string::npos;
}

void testFiles(Client &ftp) {
    std::string content, back;
    for (unsigned i = 0; i < 300000; i++) {
        content += static_cast<char>(i * 7919 >> 5);
    }
    CHECK_EQUAL(ftp.command("MKD /dir").substr(0, 3), "257");
    CHECK_EQUAL(ftp.transfer("STOR /dir/File.bin", content, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.command("SIZE /dir/file.bin"), "213 300000");
    CHECK_EQUAL(ftp.transfer("RETR /dir/file.bin", back, false).substr(0, 3), "226");
    CHECK(back == content);
    CHECK_EQUAL(ftp.transfer("RETR /dir/file.bin", back, false, "REST 299990").substr(0, 3), "226");
    CHECK(back == content.substr(299990));
    CHECK_EQUAL(ftp.transfer("STOR /dir/File.bin", content, true).substr(0, 3), "553");

    CHECK_EQUAL(ftp.transfer("STOR /dir/second", content, true).substr(0, 3), "226");
    CHECK(ftp.transfer("LIST /dir", back, false).starts_with("226"));
    CHECK(contains(back, " 300000 ") && contains(back, " File.bin\r\n") && contains(back, " second\r\n"));
    CHECK_EQUAL(ftp.protect(false).substr(0, 3), "200"); // which perms.conf forbids
    CHECK_EQUAL(ftp.transfer("RETR /dir/second", back, false).substr(0, 3), "530");
    ftp.protect(true);

    CHECK_EQUAL(ftp.command("RNFR /dir/second").substr(0, 3), "350");
    CHECK_EQUAL(ftp.command("RNTO /dir/renamed").substr(0, 3), "250");
    CHECK_EQUAL(ftp.command("DELE /dir/File.bin").substr(0, 3), "250");
    CHECK_EQUAL(ftp.command("SIZE /dir/File.bin").substr(0, 3), "550");
    CHECK_EQUAL(ftp.command("SIZE").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("NIX").substr(0, 3), "502");
}

void testUsers(Client &ftp, int port) {
    CHECK_EQUAL(ftp.command("SITE ADDGROUP NoGroup").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE ADDUSER bob ABcd1efgh! *@127.0.0.1").substr(0, 3), "200");
    CHECK(contains(ftp.command("SITE USERS"), "bob"));
    {
        Client bob(port);
        bob.secure();
        CHECK(!bob.login("bob", "wrong"));
    }
    Client bob(port);
    bob.secure();
    CHECK(bob.login("bob", "ABcd1efgh!"));
    CHECK_EQUAL(bob.command("SITE DELUSER drftpd").substr(0, 3), "500");
    CHECK_EQUAL(bob.command("DELE /dir/renamed").substr(0, 3), "530");
    CHECK_EQUAL(bob.command("MKD /bobs").substr(0, 3), "257");
}

void testNukes(Client &ftp) {
    std::string content(100000, 'x'), listing;
    ftp.command("MKD /NK");
    ftp.command("MKD /NK/rel");
    ftp.command("MKD /NK/rel/CD1");
    CHECK_EQUAL(ftp.transfer("STOR /NK/rel/CD1/file", content, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.command("SITE CHOWN bob /NK/rel/CD1/file").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE CHANGE bob credits 1MB").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE NUKES"), "200- Nukelog empty.\n200 Command okay");
    CHECK_EQUAL(ftp.command("SITE NUKE /NK/rel").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE NUKE /NK/rel -1 x").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE NUKE /NK/none 2 x").substr(0, 3), "550");
    CHECK_EQUAL(ftp.command("SITE NUKE / 2 x").substr(0, 3), "500");
    std::string answer = ftp.command("SITE NUKE /NK/rel 2 not a good one");
    CHECK(answer.ends_with("200 Nuke succeeded") && contains(answer, "bob/NoGroup with 400.0KB"));
    CHECK(contains(ftp.command("SITE USER bob"), "Credits: 600.0KB"));
    CHECK(contains(ftp.command("SITE NUKES NK"), "Path: /NK/rel - Multiplier: 2"));
    CHECK(ftp.transfer("LIST /NK/[NUKED]-rel", listing, false).starts_with("226"));
    CHECK(contains(listing, "REASON-not a good one"));
    CHECK(contains(ftp.command("MKD /NK/rel"), "already nuked for 'not a good one'"));
    CHECK_EQUAL(ftp.command("SITE UNNUKE /NK/rel sorry").substr(0, 4), "200-");
    CHECK(contains(ftp.command("SITE USER bob"), "Credits: 1.0MB"));
    CHECK_EQUAL(ftp.command("SITE UNNUKE /NK/rel").substr(0, 3), "500");
    CHECK_EQUAL(ftp.command("SIZE /NK/rel/CD1/file"), "213 100000");
    CHECK_EQUAL(ftp.command("SITE NUKE /NK/rel 0").substr(0, 4), "200-");
    CHECK_EQUAL(ftp.command("SITE WIPE -r /NK").substr(0, 3), "200");
    CHECK(contains(ftp.command("SITE NUKESCLEAN"), "Removed 1 invalid"));
    ftp.command("SITE CHANGE bob credits 0B");
}

void testAutoNuke(Client &ftp) {
    std::string content = "x", sfv = "a.txt 00000000\r\n";
    for (const char *path : {"/AN", "/NEW", "/NEW/good", "/NEW/bad", "/NEW/bad/CD1", "/NEW/approved"}) {
        CHECK_EQUAL(ftp.command(std::string("MKD ") + path).substr(0, 3), "257");
    }
    CHECK_EQUAL(ftp.transfer("STOR /NEW/good/x.nfo", content, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.transfer("STOR /NEW/bad/x.nfo", content, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.transfer("STOR /NEW/bad/CD1/x.sfv", sfv, true).substr(0, 3), "226");
    for (const char *name : {"good", "bad", "approved"}) {
        ftp.command(std::string("RNFR /NEW/") + name);
        CHECK_EQUAL(ftp.command(std::string("RNTO /AN/") + name).substr(0, 3), "250");
    }
    CHECK_EQUAL(ftp.command("SITE APPROVE /AN/approved").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE AUTONUKESCAN NEW").substr(0, 3), "500"); // which is excluded
    CHECK(contains(ftp.command("SITE AUTONUKESCAN AN"), "200 Finished"));
    CHECK_EQUAL(ftp.command("MKD /AN/empty").substr(0, 3), "257");
    CHECK(waitFor([&] { return contains(ftp.command("SITE NUKES AN"), "/AN/bad - Multiplier: 3"); }));
    CHECK(waitFor([&] { return contains(ftp.command("SITE AUTONUKES"), "/AN/empty [ AutoNuke: "); }));
    CHECK_EQUAL(ftp.command("SITE DELQUEUE /AN/good").substr(0, 3), "500");
    CHECK_EQUAL(ftp.command("SITE DELQUEUE /AN/empty").substr(0, 3), "200");
    CHECK(contains(ftp.command("SITE AUTONUKES"), "Queue empty"));
    CHECK(!contains(ftp.command("SITE NUKES"), "/AN/good") && !contains(ftp.command("SITE NUKES"), "/AN/approved"));
}

void testNukeFilter(Client &ftp) {
    CHECK_EQUAL(ftp.command("MKD /NF").substr(0, 3), "257");
    for (const char *name : {"A.Fine.Film.2024-GRP", "A.Bad.Film.2024-GRP", "An.Old.Film.1995-GRP", "An.Older.Film.197x-GRP",
                             "No.Year-GRP", "A.Film.2024-BADGRP", "A.Film.2024-Other", "Sample"}) {
        CHECK_EQUAL(ftp.command(std::string("MKD /NF/") + name).substr(0, 3), "257");
    }
    std::string nukes;
    CHECK(waitFor([&] { return contains(nukes = ftp.command("SITE NUKES NF"), "/NF/A.Film.2024-Other "); }));
    auto isNuked = [&](const std::string &path, int multiplier, const std::string &reason) {
        size_t start = nukes.find(path + " - Multiplier: " + std::to_string(multiplier));
        return start != std::string::npos && contains(nukes.substr(start, nukes.find('\n', start) - start), reason);
    };
    CHECK(isNuked("/NF/A.Bad.Film.2024-GRP", 5, "directory.contains.global.banned.string"));
    CHECK(isNuked("/NF/An.Old.Film.1995-GRP", 4, "section.banned.year"));
    CHECK(isNuked("/NF/An.Older.Film.197x-GRP", 4, "section.banned.year"));
    CHECK(isNuked("/NF/A.Film.2024-BADGRP", 3, "section.banned.group"));
    CHECK(isNuked("/NF/A.Film.2024-Other", 7, "failing.enforced.group.list"));
    CHECK(!contains(nukes, "Fine") && !contains(nukes, "No.Year") && !contains(nukes, "Sample"));
}

std::string sfvLine(const std::string &name, const std::string &content) {
    char line[100];
    auto bytes = reinterpret_cast<const Bytef *>(content.data());
    snprintf(line, sizeof line, "%s %08lx\r\n", name.c_str(), crc32(0, bytes, static_cast<uInt>(content.size())));
    return line;
}

/** A zip file with one file in it, not compressed. */
/** Such as "name -> target name -> target". */
std::string linksIn(Client &ftp, const std::string &directory) {
    std::string listing, links;
    ftp.transfer("MLSD " + directory, listing, false);
    std::regex link("slink:([^;]*);[^\r\n]*; ([^\r\n]*)");
    for (std::sregex_iterator i(listing.begin(), listing.end(), link), end; i != end; ++i) {
        links += (links.empty() ? "" : " ") + i->str(2) + " -> " + i->str(1);
    }
    return links;
}

void testLinks(Client &ftp) {
    auto becomes = [&](const std::string &directory, const std::string &links) {
        std::string now;
        if (!waitFor([&] { return (now = linksIn(ftp, directory)) == links; })) {
            CHECK_EQUAL(directory + ": " + now, directory + ": " + links);
        }
    };
    for (const char *path : {"/LK", "/LK/a", "/LK/b", "/LK/b/CD1"}) {
        CHECK_EQUAL(ftp.command(std::string("MKD ") + path).substr(0, 3), "257");
    }
    becomes("/NONFO", "LK-a -> /LK/a LK-b -> /LK/b");
    becomes("/LATEST", "a -> /LK/a b -> /LK/b");
    std::string content = "some data", sfv = sfvLine("b.rar", content);
    CHECK_EQUAL(ftp.transfer("STOR /LK/a/a.nfo", content, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.transfer("STOR /LK/b/CD1/b.sfv", sfv, true).substr(0, 3), "226");
    becomes("/NONFO", "LK-b -> /LK/b");
    becomes("/LK", "(incomplete)-b-CD1 -> /LK/b/CD1");
    CHECK_EQUAL(ftp.transfer("STOR /LK/b/CD1/b.rar", content, true).substr(0, 3), "226");
    becomes("/LK", "");
    CHECK_EQUAL(ftp.command("DELE /LK/b/CD1/b.rar").substr(0, 3), "250");
    becomes("/LK", "(incomplete)-b-CD1 -> /LK/b/CD1");
    CHECK_EQUAL(ftp.command("RNFR /LK/b").substr(0, 3), "350");
    CHECK_EQUAL(ftp.command("RNTO /LK/c").substr(0, 3), "250");
    becomes("/LK", "(incomplete)-c-CD1 -> /LK/c/CD1");
    becomes("/NONFO", "LK-c -> /LK/c");
    becomes("/LATEST", "a -> /LK/a c -> /LK/c");
    CHECK_EQUAL(ftp.command("MKD /LK/d").substr(0, 3), "257");
    becomes("/LATEST", "c -> /LK/c d -> /LK/d");
    CHECK_EQUAL(ftp.command("SITE WIPE -r /LK/c").substr(0, 3), "200");
    becomes("/LK", "");
    becomes("/NONFO", "LK-d -> /LK/d");
    becomes("/LATEST", "d -> /LK/d");
    // Links that are missing
    CHECK_EQUAL(ftp.command("SITE WIPE -r /NONFO").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("CWD /LK").substr(0, 3), "250");
    CHECK_EQUAL(ftp.command("SITE FIXLINKS").substr(0, 3), "200");
    becomes("/NONFO", "LK-d -> /LK/d");
    CHECK_EQUAL(ftp.command("CWD /").substr(0, 3), "250");
}

void testArchive(Client &ftp) {
    std::string content(1000, 'a');
    CHECK_EQUAL(ftp.command("MKD /ARC").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /AR").substr(0, 3), "257");
    for (const char *path : {"/AR/Some.Show.S02E03-GRP", "/AR/other"}) {
        CHECK_EQUAL(ftp.command(std::string("MKD ") + path).substr(0, 3), "257");
        CHECK_EQUAL(ftp.transfer(std::string("STOR ") + path + "/f", content, true).substr(0, 3), "226");
    }
    CHECK(waitFor([&] {
        return ftp.command("SIZE /ARC/Some.Show/Some.Show.Season.02/Some.Show.S02E03-GRP/f") == "213 1000";
    }));
    CHECK(ftp.command("CWD /AR/Some.Show.S02E03-GRP").starts_with("550"));
    CHECK_EQUAL(ftp.command("SIZE /AR/other/f"), "213 1000");

    CHECK(contains(ftp.command("SITE LISTARCHIVETYPES"), "ConstantMirroring"));
    CHECK_EQUAL(ftp.command("SITE ARCHIVE").substr(0, 3), "501");
    CHECK(contains(ftp.command("SITE ARCHIVE /AR/none MoveReleaseToSpecificFolder todirectory=/ARC"), "unable to be found"));
    CHECK_EQUAL(ftp.command("SITE ARCHIVE /AR/other MoveReleaseToSpecificFolder todirectory=/ARC/by.hand")
                        .substr(0, 3), "200");
    CHECK(waitFor([&] { return ftp.command("SIZE /ARC/by.hand/other/f") == "213 1000"; }));
    CHECK(waitFor([&] { return contains(ftp.command("SITE LISTARCHIVEQUEUE"), "Queue 0."); }));
}

std::string rarBlock(char type, const std::string &rest) {
    return std::string("cc") + type + std::string(2, '\0') + char(7 + rest.size()) + '\0' + rest;
}

void testSrr(Client &ftp, const fs::path &master) {
    const std::string mark("Rar!\x1a\x07\0", 7), end = rarBlock(0x7b, "");
    std::string first = mark + rarBlock(0x73, "main01") + end, second = mark + rarBlock(0x73, "main02") + end;
    std::string info = "info", junk = "junk";
    std::string sfv = sfvLine("r.r00", second) + sfvLine("r.rar", first);
    CHECK_EQUAL(ftp.command("MKD /SR").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /SR/con.rel").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /SR/con.rel/Sample").substr(0, 3), "257");
    CHECK_EQUAL(ftp.transfer("STOR /SR/con.rel/Sample/s.mkv", junk, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.transfer("STOR /SR/con.rel/r.sfv", sfv, true).substr(0, 3), "226");
    CHECK(contains(ftp.command("SITE SRR /SR/con.rel"), "550 SRR /SR/con.rel: FAILED: volume r.rar listed in the SFV is missing"));
    CHECK_EQUAL(ftp.transfer("STOR /SR/con.rel/r.r00", second, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.transfer("STOR /SR/con.rel/r.rar", first, true).substr(0, 3), "226");
    const fs::path file = master / "srr/SR/%63on.rel.srr";
    CHECK(waitFor([&] { return fs::exists(file); }));
    auto content = [&] {
        std::ifstream in(file, std::ios::binary);
        return std::string(std::istreambuf_iterator<char>(in), {});
    };
    auto ends = [](const std::string &text, const std::string &end) { return text.size() > 7 && text.ends_with(end); };
    const std::string volumes = std::string("qqq\0\0\x0e\0\x05\0r.rar", 14) + first
            + std::string("qqq\0\0\x0e\0\x05\0r.r00", 14) + second;
    CHECK(content().starts_with(std::string("iii\1\0", 5)) && ends(content(), "r.sfv" + sfv + volumes));

    CHECK_EQUAL(ftp.transfer("STOR /SR/con.rel/a.nfo", info, true).substr(0, 3), "226");
    CHECK(contains(ftp.command("SITE SRR /SR/con.rel"), "200 SRR /SR/con.rel: BUILT: 2 volumes, 2 stored files, written to "));
    CHECK(contains(content(), "a.nfo" + info) && ends(content(), volumes));
    CHECK(contains(ftp.command("SITE SRR /SR/con.rel/Sample"), "550 SRR /SR/con.rel/Sample: NO_SFV: "));
    CHECK_EQUAL(ftp.command("SITE SRR /SR/none").substr(0, 3), "550");
}

const std::string FILM_RULES = "name=films\nversion=1\nbind.1=/RC/*\nanchor=year\n"
        "vocab.resolution=720p, 1080p\nvocab.source=WEB, WEB-DL\nvocab.codec=x264\n"
        "rule.1.id=F1\nrule.1.check=name.required\nrule.1.classes=resolution, source, codec\n"
        "rule.2.id=F2\nrule.2.check=name.group\nrule.2.pattern=^[A-Za-z0-9]{2,20}$\nrule.2.action=warn\n"
        "rule.2.message=No group\nrule.3.id=F3\nrule.3.check=name.order\nrule.3.classes=resolution, source, codec\n";

/** Pages like those of IMDB and TvMaze. */
class WebSite {
public:
    WebSite() : port(freePort()), _fd(socket(AF_INET, SOCK_STREAM, 0)) {
        int on = 1;
        setsockopt(_fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        address.sin_port = htons(static_cast<uint16_t>(port));
        if (bind(_fd, reinterpret_cast<sockaddr *>(&address), sizeof address) != 0 || listen(_fd, 16) != 0) {
            throw std::runtime_error("cannot listen");
        }
        _thread = std::thread([this] {
            for (int client; (client = accept(_fd, nullptr, nullptr)) >= 0; close(client)) {
                char buffer[4096];
                long n = recv(client, buffer, sizeof buffer, 0);
                std::istringstream request(std::string(buffer, n > 0 ? static_cast<size_t>(n) : 0));
                std::string method, path;
                request >> method >> path;
                std::string body = page(path);
                std::string answer = std::string("HTTP/1.1 ") + (body.empty() ? "404 Not Found" : "200 OK")
                        + "\r\nConnection: close\r\nContent-Length: " + std::to_string(body.size()) + "\r\n\r\n" + body;
                ::send(client, answer.data(), answer.size(), MSG_NOSIGNAL);
            }
        });
    }

    ~WebSite() {
        shutdown(_fd, SHUT_RDWR);
        _thread.join();
        close(_fd);
    }

    const int port;

private:
    static std::string page(const std::string &path) {
        if (path == "/title/tt0211915/reference") {
            return "<meta property=\"og:title\" content=\"Am\u00e9lie (2001) | Comedy\"/>"
                   "<meta property=\"og:type\" content=\"video.movie\"/>"
                   "<span class=\"hero__primary-text-suffix\" data-testid=\"hero__primary-text-suffix\">(2001)</span>"
                   "<span class=\"ipc-rating-star--rating\">8.3</span>"
                   "<span class=\"ipc-rating-star--voteCount\">&nbsp;(1.2M)</span>";
        }
        if (path == "/search/shows?q=some%20show") {
            return R"([{"show":{"id":7,"premiered":"2011-04-17"}}])";
        }
        if (path == "/shows/7?embed=episodes") {
            return R"({"id":7,"url":"u7","name":"Some Show","genres":["Drama"],"status":"Ended","premiered":"2011-04-17",
                    "network":{"name":"HBO","country":{"name":"Sweden","code":"SE"}},"_embedded":{"episodes":[
                    {"id":8,"name":"First","season":1,"number":2,"airstamp":"2011-04-18T01:00:00+00:00","runtime":55}]}})";
        }
        if (path == "/servers") {
            return "<settings><servers><server url=\"http://127.0.0.1:1/upload.php\" lat=\"48.85\" lon=\"2.35\" "
                   "country=\"France\" sponsor=\"Near &amp; far\" id=\"12\"/>"
                   "<server url=\"http://127.0.0.1:1/b\" lat=\"59.9\" lon=\"10.7\" country=\"Norway\" sponsor=\"Oslo\" id=\"9\"/>"
                   "</servers></settings>";
        }
        return "";
    }

    int _fd;
    std::thread _thread;
};

/** An IRC server with one channel, where only the bot is. */
class IrcServer {
public:
    IrcServer() : port(freePort()), _listening(socket(AF_INET, SOCK_STREAM, 0)) {
        int on = 1;
        setsockopt(_listening, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        address.sin_port = htons(static_cast<uint16_t>(port));
        if (bind(_listening, reinterpret_cast<sockaddr *>(&address), sizeof address) != 0 || listen(_listening, 16) != 0) {
            throw std::runtime_error("cannot listen");
        }
        _thread = std::thread([this] {
            for (int client; (client = accept(_listening, nullptr, nullptr)) >= 0;) {
                _client = client;
                serve(client);
                _client = -1;
                close(client);
            }
        });
    }

    ~IrcServer() {
        shutdown(_listening, SHUT_RDWR);
        if (int client = _client; client >= 0) {
            shutdown(client, SHUT_RDWR);
        }
        _thread.join();
        close(_listening);
    }

    /** Whether the bot has said it, or says it soon. The colors and so on are not in the text. */
    bool hears(const std::string &text) {
        bool isHeard = waitFor([&] { return contains(heard(), text); }, 200);
        if (!isHeard) {
            std::cerr << "IRC has not heard \"" << text << "\", but:\n" << heard();
        }
        return isHeard;
    }

    std::string heard() {
        std::lock_guard lock(_mutex);
        return _heard;
    }

    void send(const std::string &line) { ::send(_client, (line + "\r\n").data(), line.size() + 2, MSG_NOSIGNAL); }

    const int port;

private:
    void serve(int client) {
        std::string input, nick;
        char buffer[4096];
        for (long n; (n = recv(client, buffer, sizeof buffer, 0)) > 0;) {
            input.append(buffer, static_cast<size_t>(n));
            for (size_t end; (end = input.find('\n')) != std::string::npos; input.erase(0, end + 1)) {
                std::string line = input.substr(0, end), command, argument;
                std::istringstream(line) >> command >> argument;
                if (command == "NICK") {
                    nick = argument;
                } else if (command == "USER") {
                    send(":irc 001 " + nick + " :Welcome");
                    send(":irc 004 " + nick + " irc 1 a b");
                    send(":irc 376 " + nick + " :End");
                } else if (command == "JOIN") {
                    send(":" + nick + "!u@h JOIN " + argument);
                    send(":irc 353 " + nick + " = " + argument + " :@" + nick + " boss");
                    send(":irc 366 " + nick + " " + argument + " :End");
                } else if (command == "WHOIS") {
                    send(":irc 311 " + nick + " " + argument + " u h * :x");
                    send(":irc 318 " + nick + " " + argument + " :End");
                } else if (command == "PING") {
                    send(":irc PONG irc " + argument);
                }
                std::lock_guard lock(_mutex);
                for (size_t i = 0; i < line.size(); i++) {
                    static const std::regex COLOR("\x03([0-9]{1,2}(,[0-9]{1,2})?)?");
                    std::cmatch color;
                    if (line[i] == '\3' && std::regex_search(line.c_str() + i, color, COLOR)) {
                        i += size_t(color.length()) - 1;
                    } else if (line[i] >= ' ' || line[i] < 0) {
                        _heard += line[i];
                    }
                }
                _heard += '\n';
            }
        }
    }

    int _listening;
    std::atomic<int> _client{-1};
    std::mutex _mutex;
    std::string _heard;
    std::thread _thread;
};

void testSitebot(Client &ftp, IrcServer &irc, int port) {
    CHECK(irc.hears("JOIN #site"));
    irc.send(":boss!u@h PRIVMSG #site :!addgroup ircgroup");
    CHECK(irc.hears("You are not allowed to do this"));
    CHECK(!contains(ftp.command("SITE GROUPS"), "ircgroup"));
    irc.send(":boss!u@h PRIVMSG drbot :!ident drftpd drftpd");
    CHECK(waitFor([&] { // it knows boss a moment later
        irc.send(":boss!u@h PRIVMSG #site :!addgroup ircgroup");
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        return contains(ftp.command("SITE GROUPS"), "ircgroup");
    }));
    CHECK(irc.hears("drftpd: ADDGROUP ircgroup"));
    irc.send(":boss!u@h PRIVMSG #site :!help");
    CHECK(irc.hears("df : "));

    CHECK_EQUAL(ftp.command("SITE ADDUSER ircuser ABcd1efgh! *@127.0.0.1").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE CHPASS ircuser ZYxw9vuts!").substr(0, 3), "200");
    CHECK(irc.hears("drftpd: ADDUSER ircuser (") && irc.hears("drftpd: CHPASS ircuser ("));
    CHECK(!contains(irc.heard(), "ABcd1efgh!") && !contains(irc.heard(), "ZYxw9vuts!"));
    Client racer(port);
    racer.secure();
    racer.command("CLNT  My$Client\x02 1.0 ");
    CHECK(racer.login("ircuser", "ZYxw9vuts!"));
    CHECK(irc.hears("ircuser: client MyClient 1.0"));
    CHECK(contains(ftp.command("SITE SWHO"), "ircuser"));

    // a race
    ftp.command("MKD /REL/irc");
    CHECK(irc.hears("NEW in REL: -> irc by drftpd"));
    std::string sfv;
    std::vector<std::string> files;
    for (int i = 0; i < 6; i++) {
        files.emplace_back(size_t(2000 + i), char('a' + i));
        sfv += sfvLine("1.r0" + std::to_string(i), files.back());
    }
    ftp.command("CWD /REL/irc");
    racer.command("CWD /REL/irc");
    std::string text = "text", damaged = "damaged";
    CHECK(ftp.transfer("STOR some.nfo", text, true).starts_with("226"));
    CHECK(ftp.transfer("STOR 1.sfv", sfv, true).starts_with("226"));
    CHECK(ftp.transfer("STOR 1.r00", files[0], true).starts_with("226"));
    CHECK(ftp.transfer("STOR 1.r01", damaged, true).starts_with("226"));
    for (size_t i = 1; i < files.size(); i++) {
        CHECK(racer.transfer("STOR 1.r0" + std::to_string(i), files[i], true).starts_with("226"));
    }
    CHECK(irc.hears("NFO in REL: -> irc/some.nfo sent by drftpd/drftpd"));
    CHECK(irc.hears("FIRST in REL: -> irc by drftpd/drftpd"));
    CHECK(irc.hears("BADCRC in REL: -> irc/1.r01 by drftpd/drftpd"));
    CHECK(irc.hears("NEW RACE LEADER in REL: -> irc : drftpd has been surpassed by ircuser"));
    CHECK(irc.hears("HALFWAY in REL: -> irc "));
    CHECK(irc.hears("COMPLETE in REL: -> irc "));
    CHECK(irc.hears("1. ircuser/") && irc.hears("2. drftpd/drftpd"));
    CHECK(!contains(irc.heard(), "1.r00 sent by")); // only what irc.announce.conf names

    ftp.command("CWD /");
    CHECK_EQUAL(ftp.command("SITE NUKE /REL/irc 2 for a test").substr(0, 3), "200");
    CHECK(irc.hears("NUKE 2X") && irc.hears("REASON : for a test") && irc.hears("NUKEES: ircuser/"));
    ftp.command("SITE WIPE -r /REL/[NUKED]-irc");
    CHECK(irc.hears("WIPE in REL: -> "));
    ftp.command("SITE DELPURGE ircuser");
    ftp.command("SITE DELGROUP ircgroup");
}

void testLookups(Client &ftp) {
    std::string listing, nfo = "see https://www.imdb.com/title/tt0211915/ for more\r\n";
    auto shows = [&](const std::string &directory, const std::string &text) {
        return waitFor([&] {
            ftp.transfer("LIST " + directory, listing, false);
            return contains(listing, text);
        });
    };
    const std::string movie = "/MV/Amelie.2001.FRENCH.720p-GRP", show = "/TV/Some.Show.S01E02.720p.HDTV-GRP";
    for (const std::string &directory : {std::string("/MV"), std::string("/TV"), movie, show}) {
        CHECK_EQUAL(ftp.command("MKD " + directory).substr(0, 3), "257");
    }
    CHECK_EQUAL(ftp.transfer("STOR " + movie + "/a.nfo", nfo, true).substr(0, 3), "226");
    CHECK(shows(movie, "[IMDB] N|A - 8.3-10 - 1200000 Votes"));
    CHECK(shows(show, "[TvMaze]-Some Show_1x02_2011-04-17_Sweden_HBO"));
    CHECK(contains(ftp.command("SITE FIND -imdbtitle amelie -imdbrating 8.1:8.5 -print"), movie));
    CHECK(contains(ftp.command("SITE FIND -imdbyear 1990:2000 -print"), "No results"));
    CHECK(contains(ftp.command("SITE FIND -tvname show -tvseason 1 -tvnumber 2 -print"), show));
    CHECK(contains(ftp.command("SITE FIND -tvname show -printtvmaze"), "Drama"));
    CHECK(contains(ftp.command("SITE TV some show s01e02"), "1x02 - First"));
    CHECK(contains(ftp.command("SITE TV other"), "No info found for other"));
    CHECK(contains(ftp.command("SITE IMDB amelie"), "not configured"));
    CHECK(contains(ftp.command("SITE CREATEIMDB /MV"), "already added to " + movie));
    CHECK_EQUAL(ftp.command("DELE " + movie + "/a.nfo").substr(0, 3), "250");
    ftp.transfer("LIST " + movie, listing, false);
    CHECK(!contains(listing, "[IMDB]"));
    CHECK(contains(ftp.command("SITE REMOVETV /TV"), "Removed TvMaze metadata for " + show));
    CHECK(contains(ftp.command("SITE CREATETV " + show), "Added TvMaze metadata to " + show));
}

void testSpeedTests(Client &ftp) {
    CHECK(contains(ftp.command("SITE SPEEDTEST nobody"), "nobody not found"));
    CHECK_EQUAL(ftp.command("SITE SPEEDTEST s1 -what").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE SLAVE s1 SET lat 48.8566").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE SLAVE s1 SET lon 2.3522").substr(0, 3), "200");
    std::string list = ftp.command("SITE SPEEDTEST s1 -list");
    CHECK(contains(list, "s1 :: Server -> Near & far (France) [<1.00 km] (12)"));
    CHECK(contains(list, "Oslo (Norway) [13") && list.find("France") < list.find("Norway"));
    CHECK(contains(ftp.command("SITE SPEEDTEST s1 77"), "Server id 77 not valid"));
    CHECK(contains(ftp.command("SITE SPEEDTEST s* 12"), "none of the test servers answered"));
    CHECK(contains(ftp.command("SITE REFRESHSPEEDTEST"), "updated"));

    std::string data(5000, 'x');
    CHECK_EQUAL(ftp.command("MKD /SPEED").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /SPEEDY").substr(0, 3), "257");
    CHECK_EQUAL(ftp.transfer("STOR /SPEED/test", data, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.transfer("STOR /SPEEDY/test", data, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.command("SIZE /SPEED/test").substr(0, 3), "550");
    CHECK_EQUAL(ftp.command("SIZE /SPEEDY/test"), "213 5000");
}

std::string videoWith(const std::vector<std::string> &languages, const std::string &general = "") {
    std::string text = "General\nFormat : Matroska\n" + general + "\nVideo\nWidth : 1 280 pixels\nBit rate : 1 Mb/s\n";
    for (size_t i = 0; i < languages.size(); i++) {
        text += "\nAudio #" + std::to_string(i + 1) + "\nFormat : AC-3\n";
        text += languages[i].empty() ? "" : "Language : " + languages[i] + "\n";
    }
    return text + "\nText\nLanguage : English\n";
}

void testMediaInfo(Client &ftp, const fs::path &slave) {
    auto upload = [&](const std::string &directory, std::string content) {
        CHECK_EQUAL(ftp.command("MKD " + directory).substr(0, 3), "257");
        return ftp.transfer("STOR " + directory + "/v.mkv", content, true);
    };
    std::string listing;
    CHECK_EQUAL(ftp.command("MKD /ME").substr(0, 3), "257");
    CHECK_EQUAL(upload("/ME/two", videoWith({"English (US)", "fre"})).substr(0, 3), "226");
    ftp.transfer("LIST /ME/two", listing, false);
    CHECK(contains(listing, "[VIDEO]-[Unknown]_1280x[Unknown]@1Mb-s_"));
    CHECK(contains(listing, "[AUDIO]-fre_AC-3@") && contains(listing, "[SUB]-English-[SUB]"));
    CHECK(waitFor([&] { return ftp.command("SIZE /BYLANG/French/two/v.mkv").starts_with("213"); }));
    CHECK_EQUAL(ftp.command("SIZE /BYLANG/English/two/v.mkv").substr(0, 3), "213");

    CHECK_EQUAL(upload("/ME/dutch", videoWith({"Dutch"})).substr(0, 3), "226");
    CHECK_EQUAL(upload("/ME/none", videoWith({""})).substr(0, 3), "226");
    CHECK_EQUAL(upload("/ME/dutch-OK", videoWith({"Dutch"})).substr(0, 3), "226");
    CHECK_EQUAL(ftp.command("MKD /ME/deep").substr(0, 3), "257");
    CHECK_EQUAL(upload("/ME/deep/Sample", videoWith({"nl"})).substr(0, 3), "226");
    ftp.transfer("LIST /ME", listing, false);
    CHECK(contains(listing, "[NUKED]-dutch\r") && contains(listing, "[NUKED]-none") && contains(listing, " dutch-OK"));
    CHECK(contains(listing, "[NUKED]-deep") && contains(listing, " two"));
    CHECK(contains(ftp.command("SITE NUKES"), "Audio language not allowed (found: [Dutch], allowed: [german, eng])"));

    std::string cut = videoWith({"German"}, "General compliance : File size 5 is less than expected size at least 9\n");
    CHECK(contains(upload("/ME/cut", cut), "226- mediainfo: v.mkv is not valid, it was deleted"));
    CHECK_EQUAL(ftp.command("SIZE /ME/cut/v.mkv").substr(0, 3), "550");
    CHECK(!fs::exists(slave / "site/ME/cut/v.mkv"));
}

void testRulesCheck(Client &ftp, const fs::path &file) {
    const std::string good = "A.Film.2020.1080p.WEB-DL.x264-GRP";
    CHECK_EQUAL(ftp.command("MKD /RC").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /RC/" + good), "257 \"/RC/" + good + "\" created.");
    CHECK(ftp.command("MKD /RC/A.Film.2020.x264").starts_with("257- Rules films/1 F2 [warn] No group ("));
    CHECK_EQUAL(ftp.command("MKD /RC/A.Film.2020.x264/CD1"), "257 \"/RC/A.Film.2020.x264/CD1\" created.");
    CHECK(contains(ftp.command("SITE RULESET /RC"), "F2 [warn] name.group: No group"));
    CHECK(contains(ftp.command("SITE RULESET /none"), "No rule set applies to /none"));
    CHECK(contains(ftp.command("SITE RULESCHECK -name " + good + " /RC"), "version 1: name pass"));
    CHECK(contains(ftp.command("SITE RULESCHECK -name A.Film.2020.WEB.720p.x264-GRP /RC"),
                   "F3 [info] name.order (resolution (720p) must come before source (WEB))"));
    CHECK(contains(ftp.command("SITE RULESCHECK /RC/A.Film.2020.x264"), "F1 [info] name.required (missing: "));
    CHECK_EQUAL(ftp.command("SITE RULESCHECK /RC").substr(0, 3), "550");
    CHECK_EQUAL(ftp.command("SITE RULESCHECK -name").substr(0, 3), "501");

    write(file, FILM_RULES + "rule.4.id=F1\n"); // the version before stays
    CHECK_EQUAL(ftp.command("SITE RELOAD").substr(0, 3), "200");
    std::string status = ftp.command("SITE RULESET -status");
    CHECK(contains(status, "films.rules: films, version 1, 3 rules, NEWER FILE REJECTED - "));
    CHECK(contains(status, "gone.rules: DISABLED - "));
}

void testRequests(Client &ftp, int port) {
    CHECK_EQUAL(ftp.command("SITE ADDUSER wisher ABcd1efgh! *@127.0.0.1").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE ADDGROUP request").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE CHGRP wisher request").substr(0, 3), "200");
    Client wisher(port);
    wisher.secure();
    CHECK(wisher.login("wisher", "ABcd1efgh!"));
    CHECK_EQUAL(wisher.command("SITE REQUEST one"), "257 one added to requests");
    CHECK_EQUAL(wisher.command("SITE REQUEST one"), "500 Request already exists");
    CHECK_EQUAL(wisher.command("SITE REQUEST a/b").substr(0, 3), "530");
    CHECK_EQUAL(wisher.command("SITE REQUEST not.this").substr(0, 3), "530");
    CHECK_EQUAL(wisher.command("SITE REQUEST two").substr(0, 3), "257");
    CHECK(contains(wisher.command("SITE REQUEST three"), "max(2)"));
    CHECK(contains(ftp.command("SITE REQUESTS"), "[2] two by wisher on "));

    std::string first(1000, '1'), second(500, '2'), sfv = sfvLine("1.r00", first) + sfvLine("1.r01", second);
    const std::string one = "/REQUESTS/REQUEST-by.wisher-one/";
    CHECK(contains(wisher.command("SITE REQFILLED one"), "one is empty"));
    CHECK_EQUAL(wisher.transfer("STOR " + one + "1.sfv", sfv, true).substr(0, 3), "226");
    CHECK_EQUAL(wisher.transfer("STOR " + one + "1.r00", first, true).substr(0, 3), "226");
    CHECK(contains(wisher.command("SITE REQFILLED one"), "has 1 of the 2 files"));
    CHECK_EQUAL(wisher.transfer("STOR " + one + "1.r01", second, true).substr(0, 3), "226");
    std::string filled = wisher.command("SITE REQFILLED one");
    CHECK(contains(filled, "Credited to the uploaders: wisher") && contains(filled, "200 one filled"));
    CHECK_EQUAL(ftp.command("SIZE /REQUESTS/FILLED-for.wisher-one/1.r00"), "213 1000");

    CHECK_EQUAL(ftp.command("SITE RENUSER wisher asker").substr(0, 3), "200");
    CHECK(contains(ftp.command("SITE REQUESTS"), "[1] two by asker on "));
    CHECK_EQUAL(ftp.command("CWD /REQUESTS/REQUEST-by.asker-two").substr(0, 3), "250");
    CHECK_EQUAL(ftp.command("CWD /").substr(0, 3), "250");
    CHECK_EQUAL(ftp.command("SITE DELUSER asker").substr(0, 3), "200");
    CHECK(contains(ftp.command("SITE REQUESTS"), "Currently no requests"));
    CHECK(ftp.command("CWD /REQUESTS/REQUEST-by.asker-two").starts_with("550"));
}

void testAutoFreeSpace(Client &ftp) {
    std::string content(1000, 'f');
    for (const char *path : {"/AF", "/AF/x", "/AF/x/keep", "/AF/x/old", "/AF/x/new", "/AF/other"}) {
        CHECK_EQUAL(ftp.command(std::string("MKD ") + path).substr(0, 3), "257");
        CHECK_EQUAL(ftp.transfer(std::string("STOR ") + path + "/f", content, true).substr(0, 3), "226");
    }
    // "f" itself is excluded, and nothing is on a slave in an empty directory
    CHECK_EQUAL(ftp.command("MKD /AF/x/empty").substr(0, 3), "257");
    CHECK(waitFor([&] { return ftp.command("CWD /AF/x/new").starts_with("550"); }));
    CHECK(ftp.command("CWD /AF/x/old").starts_with("550"));
    for (const char *path : {"/AF/x/keep", "/AF/other", "/AF/x/empty"}) {
        CHECK_EQUAL(ftp.command(std::string("CWD ") + path).substr(0, 3), "250");
    }
    CHECK_EQUAL(ftp.command("SIZE /AF/x/f"), "213 1000");
}

void testTraffic(Client &ftp, int port) {
    std::string content(400000, 't');
    CHECK_EQUAL(ftp.command("SITE ADDUSER slow ABcd1efgh! *@127.0.0.1").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("MKD /TR").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /TR/ban").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /TR/slow").substr(0, 3), "257");
    auto login = [&](Client &client) {
        client.secure();
        return client.login("slow", "ABcd1efgh!");
    };
    { // at most 100 KB/s
        Client slow(port);
        CHECK(login(slow));
        auto start = std::chrono::steady_clock::now();
        CHECK_EQUAL(slow.transfer("STOR /TR/limited", content, true).substr(0, 3), "226");
        CHECK(std::chrono::steady_clock::now() - start > std::chrono::milliseconds(2500));
        CHECK(ftp.transfer("RETR /TR/limited", content, false).starts_with("226"));
        CHECK_EQUAL(content.size(), 400000u);
    }
    { // too slow
        Client slow(port), second(port);
        CHECK(login(slow) && login(second));
        content.resize(1000);
        CHECK(slow.transfer("STOR /TR/slow/file", content, true, "", true).starts_with("426"));
        CHECK_EQUAL(slow.command("SIZE /TR/slow/file"), "213 1000"); // what has arrived stays
        CHECK(contains(ftp.command("SITE USER slow"), "Total uploaded: 401.0KB"));
        std::string answer = slow.transfer("STOR /TR/ban/file", content, true, "", true);
        CHECK(answer.starts_with("426") && contains(answer, "Be faster"));
        CHECK(second.command("NOOP").starts_with("421"));
        CHECK(ftp.command("SIZE /TR/ban/file").starts_with("550"));
        Client again(port);
        CHECK(!login(again));
    }
}

void testTrial(Client &ftp) {
    CHECK_EQUAL(ftp.command("SITE ADDGROUP trial").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE ADDGROUP member").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE GADDUSER trial tim ABcd1efgh! *@127.0.0.1").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE GADDUSER trial tom ABcd1efgh! *@127.0.0.1").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE CHGRP slow trial").substr(0, 3), "200");
    std::string top = ftp.command("SITE TOP");
    CHECK(contains(top, "[ Test - 3 Racers - Top 1 Will Stay - ("));
    CHECK(contains(top, "[ 01 ] slow/NoGroup ( ") && contains(top, "Above Quota ) is currently PASSING."));
    CHECK(contains(top, "[ 02 ] tim/trial ( 0B Up )"));
    CHECK(!contains(ftp.command("SITE CUT"), "slow/") && contains(ftp.command("SITE CUT 2"), "tim/"));
    CHECK(!contains(ftp.command("SITE CUT 2"), "tom/"));
    CHECK(contains(ftp.command("SITE PASSED slow"), "Is Currently Passing - Rank : 1 "));
    CHECK(contains(ftp.command("SITE PASSED tom"), "Beat tim."));
    CHECK(contains(ftp.command("SITE PASSED drftpd"), "User: drftpd Not Found"));
    CHECK_EQUAL(ftp.command("SITE ENDMONTH").substr(0, 3), "200");
    std::string slow = ftp.command("SITE USER slow");
    CHECK(contains(slow, "member") && !contains(slow, "trial"));
    CHECK(contains(ftp.command("SITE GINFO deleted"), "tim") && contains(ftp.command("SITE GINFO deleted"), "tom"));
    CHECK(contains(ftp.command("SITE TOP"), "- 0 Racers"));
}

void testStatus(Client &ftp) {
    std::string content(30000, 'x');
    CHECK_EQUAL(ftp.command("MKD /ST").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("CWD /ST").substr(0, 3), "250");
    CHECK_EQUAL(ftp.transfer("STOR a.r00", content, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.transfer("STOR b.r00", content, true).substr(0, 3), "226");

    std::string ranks = ftp.command("SITE ALUP");
    CHECK(contains(ranks, "[ 1] drftpd") && contains(ranks, "bob"));
    CHECK(!contains(ftp.command("SITE DAYUP 1"), "bob"));
    CHECK(!contains(ftp.command("SITE ALUP 10 -bob"), "drftpd"));
    CHECK(contains(ftp.command("SITE GWKUP"), "NoGroup"));
    CHECK(contains(ftp.command("SITE TRAFFIC"), "Day Downloads"));
    CHECK(contains(ftp.command("SITE STATS drftpd"), "MNUP"));
    CHECK_EQUAL(ftp.command("SITE STATS nobodyx"), "200 No such user: nobodyx");
    CHECK_EQUAL(ftp.command("SITE STATS").substr(0, 3), "501");

    CHECK(contains(ftp.command("SITE NEW"), "[ 1]"));
    CHECK_EQUAL(ftp.command("SITE NEW nosection").substr(0, 3), "501");
    CHECK(contains(ftp.command("SITE STATUS os,cpu"), "CPU: "));
    CHECK(contains(ftp.command("SITE STATUS network"), "1 online / 1 total"));
    CHECK(contains(ftp.command("SITE STATUS hw"), "s1: "));
    CHECK(contains(ftp.command("SITE STATUS hw s1"), "Root "));
    CHECK(contains(ftp.command("SITE STATUS hw s9"), "no such slave"));
    CHECK(contains(ftp.command("SITE SLAVEUPTIME s1"), "s1 has been online for"));

    CHECK_EQUAL(ftp.command("SITE XDUPE"), "200 Extended dupe mode is disabled.");
    CHECK(!contains(ftp.command("STOR a.r00"), "X-DUPE"));
    CHECK_EQUAL(ftp.command("SITE XDUPE 5").substr(0, 3), "504");
    CHECK_EQUAL(ftp.command("SITE XDUPE 3").substr(0, 3), "200");
    CHECK(contains(ftp.command("STOR a.r00"), "X-DUPE: a.r00\n553- X-DUPE: b.r00\n553 "));
    CHECK_EQUAL(ftp.command("SITE XDUPE 1").substr(0, 3), "200");
    CHECK(contains(ftp.command("PRET STOR b.r00"), "X-DUPE: a.r00 b.r00\n553 "));
    CHECK_EQUAL(ftp.command("PRET STOR c.r00").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE XDUPE 0").substr(0, 3), "200");

    std::string fingerprint = "SHA256:";
    for (int i = 0; i < 32; i++) {
        fingerprint += "A7";
    }
    CHECK_EQUAL(ftp.command("SITE CERT"), "200 No client certificate on this connection");
    CHECK_EQUAL(ftp.command("SITE CERT add").substr(0, 3), "550");
    CHECK_EQUAL(ftp.command("SITE CHANGE drftpd cert add " + fingerprint).substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE CHANGE drftpd cert add " + fingerprint).substr(0, 3), "550");
    CHECK(contains(ftp.command("SITE CERT list"), fingerprint + " added 20"));
    CHECK_EQUAL(ftp.command("SITE CERT del " + fingerprint).substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE CERT del " + fingerprint).substr(0, 3), "550");
    CHECK(ftp.command("SITE CERT list").starts_with("200 0 certificate(s)"));

    CHECK_EQUAL(ftp.command("CWD /").substr(0, 3), "250");
    CHECK_EQUAL(ftp.command("SITE WIPE -r /ST").substr(0, 3), "200");
}

/** With a second slave. */
void testMirror(Client &ftp, const std::string &slaveProgram, const fs::path &directory, const fs::path &archiveConf) {
    std::string content(200000, 'm'), more(1000, 'n'), listing;
    CHECK_EQUAL(ftp.command("SITE ADDSLAVE s2").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE SLAVE s2 ADDMASK *@127.0.0.1").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("MKD /pre").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /pre/rel").substr(0, 3), "257");
    CHECK_EQUAL(ftp.transfer("STOR /pre/rel/a", content, true).substr(0, 3), "226"); // waits for s2
    CHECK(contains(ftp.command("SITE LISTJOBS"), "file=/pre/rel/a,dest=[s1,s2]"));
    CHECK_EQUAL(ftp.command("RNFR /pre/rel/a").substr(0, 3), "350");
    CHECK_EQUAL(ftp.command("RNTO /pre/rel/b").substr(0, 3), "250"); // the job follows
    write(directory / "site/pre/rel/c", "something else"); // which is in the way

    Program running(slaveProgram, directory);
    auto isOnSecond = [&](const std::string &path) {
        return contains(ftp.command("MLST " + path), "x.slaves=s1,s2;");
    };
    auto fileOnSecond = [&](const std::string &path) {
        std::ifstream in(directory / "site" / path);
        return std::string(std::istreambuf_iterator<char>(in), {});
    };
    CHECK(waitFor([&] { return isOnSecond("/pre/rel/b"); }));
    CHECK(fileOnSecond("pre/rel/b") == content);
    ftp.transfer("STOR /pre/rel/x.nfo", more, true); // not mirrored
    if (contains(ftp.command("SITE LISTJOBS"), "jobs is 0")) {
        CHECK(contains(ftp.command("SITE ADDJOB /pre/rel/x.nfo 5 1 s2"), "transferNum=1,priority=5]"));
    }
    CHECK(waitFor([&] { return contains(ftp.command("MLST /pre/rel/x.nfo"), "x.slaves=s2;"); })); // moved
    CHECK(fileOnSecond("pre/rel/x.nfo") == more);

    CHECK_EQUAL(ftp.command("SITE ADDJOB /pre/rel/b 5 3 s1 s2").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE ADDJOB /pre/rel/b 5").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE ADDJOB /pre/none 5 1 s1").substr(0, 3), "500");
    CHECK_EQUAL(ftp.command("SITE STOPJOBS").substr(0, 3), "200");
    CHECK_EQUAL(ftp.transfer("STOR /pre/rel/d", content, true).substr(0, 3), "226");
    CHECK(contains(ftp.command("SITE LISTJOBS"), "file=/pre/rel/d,"));
    CHECK(contains(ftp.command("SITE LISTRUNNINGJOBS"), "Total # of jobs is 1"));
    CHECK_EQUAL(ftp.command("SITE REMOVEJOB 0").substr(0, 3), "501");
    CHECK(contains(ftp.command("SITE REMOVEJOB 1-99"), "Removed job Job["));
    ftp.command("DELE /pre/rel/d");
    ftp.transfer("STOR /pre/rel/d", content, true);

    CHECK_EQUAL(ftp.command("SITE PRE /pre/rel").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE PRE /pre/rel NOSECTION").substr(0, 3), "500");
    CHECK_EQUAL(ftp.command("SITE PRE /pre/none DONE").substr(0, 3), "500"); // no such section
    ftp.command("MKD /DONE");
    CHECK_EQUAL(ftp.command("SITE PRE /pre/none DONE").substr(0, 3), "550");
    std::string answer = ftp.command("SITE PRE /pre/rel DONE");
    CHECK(contains(answer, "to drftpd\n250 "));
    CHECK(contains(ftp.command("SITE LISTJOBS"), "Total # of jobs is 0"));
    CHECK(isOnSecond("/DONE/rel/b"));
    CHECK_EQUAL(ftp.command("SITE STARTJOBS").substr(0, 3), "200");

    CHECK_EQUAL(ftp.command("SITE UNMIRROR /none").substr(0, 3), "500");
    CHECK_EQUAL(ftp.command("SITE UNMIRROR /DONE").substr(0, 3), "200");
    CHECK(!isOnSecond("/DONE/rel/b"));
    CHECK_EQUAL(ftp.transfer("RETR /DONE/rel/b", listing, false).substr(0, 3), "226");
    CHECK(listing == content);
    CHECK_EQUAL(ftp.command("SITE WIPE -r /DONE").substr(0, 3), "200");

    CHECK_EQUAL(ftp.command("MKD /AR/slave.rel").substr(0, 3), "257");
    CHECK_EQUAL(ftp.transfer("STOR /AR/slave.rel/f", content, true).substr(0, 3), "226");
    CHECK(waitFor([&] { return contains(ftp.command("MLST /ARC/slave.rel/f"), "x.slaves=s2;"); }));
    CHECK(waitFor([&] { return fileOnSecond("ARC/slave.rel/f") == content; })); // the slave moves it a moment later
    CHECK_EQUAL(ftp.command("SITE WIPE -r /ARC").substr(0, 3), "200");
    CHECK(contains(ftp.command("SITE DELSLAVE s2"), "550 ")); // a rule of the archive needs it
    write(archiveConf, "cycletime=1s\n");
    CHECK_EQUAL(ftp.command("SITE RELOAD").substr(0, 3), "200");
    CHECK_EQUAL(ftp.command("SITE DELSLAVE s2").substr(0, 3), "200");
}

void testDoctor(Client &ftp) {
    std::string reply = ftp.command("SITE DOCTOR");
    CHECK(contains(reply, " definitions in commands/irc") && contains(reply, "OK   network: master.ip: all interfaces"));
    CHECK(contains(reply, " tls: certificate for FTP clients (config/drftpd.key) "));
    CHECK(contains(reply, "s1 is online, ") && contains(reply, "s1 has no pasv_addr, clients are given 127.0.0.1 (loopback)"));
    CHECK(contains(reply, " OK, ") && contains(reply, " 0 FAIL"));
    reply = ftp.command("SITE DOCTOR Slaves");
    CHECK(contains(reply, "s1 is online, ") && !contains(reply, "tls"));
    CHECK_EQUAL(ftp.command("SITE DOCTOR nothing").substr(0, 3), "501");

    CHECK(contains(ftp.command("SITE FAIRNESS"), "[user] drftpd ["));
    CHECK(contains(ftp.command("SITE FAIRNESS drftpd"), "[Fairness-Ratio: "));
    CHECK(contains(ftp.command("SITE FAIRNESS =siteop"), "[user] drftpd ["));
    CHECK_EQUAL(ftp.command("SITE FAIRNESS nobody").substr(0, 3), "550");
    CHECK_EQUAL(ftp.command("SITE FAIRNESS =nothing").substr(0, 3), "550");
    CHECK_EQUAL(ftp.command("SITE FAIRNESS a b").substr(0, 3), "501");
}

void testFind(Client &ftp, int port) {
    std::string content(3000, 'f'), listing;
    for (const char *path : {"/FD", "/FD/Some.Show.S01-GRP", "/FD/other_dir", "/FE", "/FE/some.show.s01-grp"}) {
        CHECK_EQUAL(ftp.command(std::string("MKD ") + path).substr(0, 3), "257");
    }
    CHECK_EQUAL(ftp.command("SITE ADDUSER finder ABcd1efgh! *@127.0.0.1").substr(0, 3), "200");
    Client finder(port);
    finder.secure();
    CHECK(finder.login("finder", "ABcd1efgh!"));
    const std::string file = "/FD/other_dir/a file.bin", other = "/FD/other_dir/b.bin";
    CHECK_EQUAL(finder.transfer("STOR " + file, content, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.transfer("STOR " + other, content, true).substr(0, 3), "226");

    auto found = [](Client &client, const std::string &what) { // the paths
        std::string answer = client.command("SITE FIND " + what + " -print"), paths;
        for (size_t at = 0; (at = answer.find("200- /", at)) != std::string::npos; at++) {
            paths += answer.substr(at + 5, answer.find_first_of("\r\n", at) - at - 5) + " ";
        }
        return paths;
    };
    const std::string show = "/FD/Some.Show.S01-GRP ", second = "/FE/some.show.s01-grp ";
    CHECK_EQUAL(found(ftp, "-name \"show some\" -section FD"), show);
    CHECK_EQUAL(found(ftp, "-name show* -regex /F.*"), show + second);
    CHECK_EQUAL(found(ftp, "-exact Some.Show.S01-GRP -sort \"size desc\""), show);
    CHECK_EQUAL(found(ftp, "-endswith bin -size 2KB:3KB -section FD"), file + " " + other + " ");
    CHECK_EQUAL(found(ftp, "-user finder -f -slaves s1 -age 2020.01.01:"), file + " ");
    CHECK_EQUAL(found(ftp, "-user finder -age :2020.01.01"), "");
    CHECK_EQUAL(found(ftp, "-d -section FD -limit 1"), show);
    CHECK_EQUAL(found(ftp, "-limit 5"), ""); // not everything
    CHECK(contains(ftp.command("SITE FIND -exact b.bin -printf \"#f in #H, ##\""), "200- b.bin in other_dir, ##"));
    CHECK(contains(ftp.command("SITE FIND -name sh* -print"), "550 Wildcards"));
    CHECK_EQUAL(ftp.command("SITE FIND -name").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE FIND -size 3:2 -print").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE FIND -exact b.bin").substr(0, 3), "501"); // nothing to do
    CHECK(contains(ftp.command("SITE FIND options limit"), "200 <amount> # "));
    CHECK(contains(ftp.command("SITE FIND actions"), "-delete, -deletefromslaves, -nuke, "));
    CHECK(contains(ftp.command("SITE SEARCH other dir"), "200- /FD/other_dir"));
    CHECK(contains(ftp.command("SITE DUPE a file.bin"), "200- " + file));

    std::string dupes = ftp.command("SITE FIND -dupe -name show");
    CHECK(contains(dupes, "KEEP /FD/Some.Show.S01-GRP (created ") && contains(dupes, "SKIP (active) /FE/some.show.s01-grp"));
    CHECK(contains(ftp.command("SITE FIND -exact b.bin -deletefromslaves s1"), "last copy"));
    CHECK(contains(finder.command("SITE FIND -exact b.bin -wipe"), "You do not have the proper permissions for -wipe"));
    CHECK(contains(finder.command("SITE FIND -exact b.bin -delete"), "Access denied for " + other));
    CHECK(contains(finder.command("SITE FIND -exact \"a file.bin\" -delete"), "Deleted " + file));
    CHECK_EQUAL(ftp.command("SIZE " + file).substr(0, 3), "550");
    CHECK(contains(ftp.command("SITE FIND -exact other_dir -nuke \"2 not good\""), "Successfully nuked /FD/other_dir"));
    CHECK(contains(ftp.command("SITE FIND -exact [NUKED]-other_dir -unnuke good"), "Successfully unnuked /FD/other_dir"));
    CHECK(contains(ftp.command("SITE FIND -section FD -wipe"), "Wiped /FD/Some.Show.S01-GRP"));
    CHECK_EQUAL(ftp.transfer("LIST /FD", listing, false).substr(0, 3), "226");
    CHECK(!contains(listing, "other_dir"));
}

void testAccountRules(Client &ftp, int port) {
    CHECK(contains(ftp.command("SITE ADDUSER eve abc"), "Unable to add PASSWORD"));
    CHECK(contains(ftp.command("SITE CHPASS bob abc"), "Unable to add PASSWORD"));
    CHECK(contains(ftp.command("SITE ADDUSER eve ABcd1efgh! *@*"), "Unable to add IP"));
    CHECK(contains(ftp.command("SITE ADDIP bob *@10.0.0.0/8"), "Unable to add IP"));
    CHECK(contains(ftp.command("SITE ADDIP bob *@10.0.0.0/33"), "the prefix length must be"));
    CHECK(contains(ftp.command("SITE SLAVE s1 ADDMASK *"), "Unable to add IP"));
    CHECK(!contains(ftp.command("SITE USERS"), "eve"));
    CHECK_EQUAL(ftp.command("SITE ADDNOTE bob is nice"), "200 Note Added");
    CHECK(contains(ftp.command("SITE USER bob"), "Note #1 - is nice."));
    CHECK_EQUAL(ftp.command("SITE DELNOTE bob 2").substr(0, 3), "500");
    CHECK_EQUAL(ftp.command("SITE DELNOTE bob 1"), "200 Note Removed");
    CHECK_EQUAL(ftp.command("SITE SETEXPIRE bob soon").substr(0, 3), "501");
    CHECK_EQUAL(ftp.command("SITE SETEXPIRE bob 2020-01-31").substr(0, 3), "200");
    CHECK(contains(ftp.command("SITE USER bob"), "Expires: Fri Jan 31 "));
    {
        Client bob(port);
        bob.secure();
        CHECK(!bob.login("bob", "ABcd1efgh!"));
    }
    CHECK_EQUAL(ftp.command("SITE REMOVEEXPIRE bob").substr(0, 3), "200");
    Client bob(port);
    bob.secure();
    CHECK(bob.login("bob", "ABcd1efgh!"));
}

void testPlugin(Client &ftp, const fs::path &config) {
    std::string data = "x";
    ftp.command("CWD /dir");
    CHECK(contains(ftp.transfer("STOR a.txt", data, true), "Thank you, drftpd!"));
    CHECK_EQUAL(ftp.transfer("STOR b.exe", data, true), "553 Files with .exe are not wanted here");
    // the three uploads of this directory; events come a little later
    CHECK(waitFor([&] { return ftp.command("SITE UPLOADS") == "200 /dir: 3 uploads"; }));
    CHECK(ftp.transfer("LIST", data, false).starts_with("226"));
    CHECK(contains(data, " [ 3 uploads ]\r\n"));
    CHECK(contains(ftp.command("SITE HELP SITE UPLOADS"), "SITE UPLOADS [<directory>]"));
    write(config / "plugins/example.conf", "refused=.txt\n");
    CHECK_EQUAL(ftp.command("SITE RELOAD").substr(0, 3), "200");
    data = "x";
    CHECK_EQUAL(ftp.transfer("STOR c.txt", data, true).substr(0, 3), "553");
    CHECK_EQUAL(ftp.transfer("STOR c.exe", data, true).substr(0, 3), "226");
}

std::string zipOf(const std::string &name, const std::string &content) {
    std::string zip;
    auto number = [&zip](unsigned long value, int bytes) {
        for (; bytes > 0; bytes--, value >>= 8) {
            zip += static_cast<char>(value & 0xFF);
        }
    };
    auto common = [&] { // of both headers: version, flags, method, time, date, checksum, sizes, lengths
        number(20, 2), number(0, 2), number(0, 2), number(0, 2), number(0x21, 2);
        number(crc32(0, reinterpret_cast<const Bytef *>(content.data()), static_cast<uInt>(content.size())), 4);
        number(content.size(), 4), number(content.size(), 4), number(name.size(), 2), number(0, 2);
    };
    number(0x04034B50, 4), common();
    zip += name + content;
    const size_t directory = zip.size();
    number(0x02014B50, 4), number(20, 2), common();
    number(0, 2), number(0, 2), number(0, 2), number(0, 4), number(0, 4);
    zip += name;
    const size_t end = zip.size();
    number(0x06054B50, 4), number(0, 4), number(1, 2), number(1, 2);
    number(end - directory, 4), number(directory, 4), number(0, 2);
    return zip;
}

void testZipscript(Client &ftp) {
    const std::string first(3000, 'a'), second(70000, 'b');
    const std::string sfv = "; made for a test\r\n" + sfvLine("1.r00", first) + sfvLine("1.r01", second);
    std::string listing;
    auto upload = [&ftp](const std::string &name, std::string content) {
        return ftp.transfer("STOR " + name, content, true);
    };
    auto list = [&] {
        CHECK(ftp.transfer("LIST", listing, false).starts_with("226"));
        return listing;
    };
    ftp.command("MKD /REL");
    ftp.command("MKD /REL/one");
    ftp.command("CWD /REL/one");
    CHECK_EQUAL(upload("1.r00", first).substr(0, 3), "533"); // the .sfv comes first
    CHECK_EQUAL(upload("some.nfo", "text").substr(0, 3), "226");
    CHECK_EQUAL(upload("1.sfv", sfv).substr(0, 3), "226");
    CHECK(contains(list(), "1.r00-MISSING") && contains(listing, "1.r01-MISSING") && contains(listing, "0 of 2 files"));
    CHECK_EQUAL(upload("2.sfv", sfv).substr(0, 3), "533");
    CHECK_EQUAL(upload("other.rar", first).substr(0, 3), "533"); // not in the .sfv

    std::string reply = upload("1.r00", first);
    CHECK(reply.starts_with("226") && contains(reply, "checksum match") && contains(reply, "drftpd"));
    CHECK(contains(list(), "1 of 2 files") && !contains(listing, "1.r00-MISSING"));
    CHECK(contains(upload("1.r01", "damaged"), "checksum mismatch"));
    CHECK_EQUAL(ftp.command("SIZE 1.r01").substr(0, 3), "550"); // it was deleted
    CHECK(contains(ftp.command("SITE RESCAN"), "1.r01") && contains(ftp.command("SITE RESCAN"), "MISSING"));
    CHECK(contains(upload("1.r01", second), "checksum match"));
    CHECK(contains(list(), "2 of 2 files") && !contains(listing, "MISSING"));
    reply = ftp.command("SITE RESCAN noforce");
    CHECK(contains(reply, "1.r00(OK)") && contains(reply, "1.r01(OK)"));
    CHECK(contains(ftp.command("CWD /REL/one"), "drftpd")); // the race results

    // What is there before the .sfv is checked with it
    ftp.command("MKD /early");
    ftp.command("CWD /early");
    CHECK_EQUAL(upload("1.r00", first).substr(0, 3), "226");
    CHECK_EQUAL(upload("1.r01", "damaged").substr(0, 3), "226");
    CHECK_EQUAL(upload("1.sfv", sfv).substr(0, 3), "226");
    CHECK(contains(list(), "1.r01-MISSING") && contains(listing, "1 of 2 files"));
    ftp.command("DELE 1.sfv");
    CHECK(!contains(list(), "MISSING"));

    ftp.command("MKD /zips");
    ftp.command("CWD /zips");
    CHECK_EQUAL(upload("a.zip", zipOf("file_id.diz", "A release [01/02]")).substr(0, 3), "226");
    CHECK(contains(list(), "1 of 2 zip files"));
    CHECK(contains(ftp.command("CWD /zips"), "A release"));
    upload("b.zip", "PK\x03\x04, but damaged");
    CHECK_EQUAL(ftp.command("SIZE b.zip").substr(0, 3), "550");
    CHECK(contains(ftp.command("SITE RESCAN"), "a.zip - Zip integrity check OK"));
    CHECK(contains(ftp.command("SITE SECTIONS"), "REL"));
    CHECK(contains(ftp.command("SITE INDEXSTATUS"), "Entries in the index: "));
}

void testDupeCheck(Client &ftp, const fs::path &permissions) {
    std::string data = "x";
    ftp.command("MKD /DU");
    ftp.command("MKD /secret");
    ftp.command("MKD /secret/covert");
    write(permissions / "perms.conf", read(permissions / "perms.conf.dist") + "\ndupecheck * *\nprivpath /secret/* !*\n");
    CHECK_EQUAL(ftp.command("SITE RELOAD").substr(0, 3), "200");
    ftp.command("CWD /DU");
    CHECK_EQUAL(ftp.command("MKD one"), "400 DUPE: /REL/one");
    CHECK_EQUAL(ftp.command("MKD covert"), "400 DUPE: this name is already on the site");
    CHECK_EQUAL(ftp.transfer("STOR 1.r01", data, true), "400 DUPE: /REL/one/1.r01");
    CHECK_EQUAL(ftp.transfer("STOR 1.R01", data, true).substr(0, 3), "226");
    CHECK_EQUAL(ftp.command("MKD Sample").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /dir/Sample").substr(0, 3), "257"); // exempt
    CHECK(contains(ftp.command("SITE UNDUPE on?"), "Unduped: /REL/one\n"));
    CHECK_EQUAL(ftp.command("MKD one").substr(0, 3), "257");
    CHECK_EQUAL(ftp.command("MKD /dir/one"), "400 DUPE: /DU/one");
}

void test(const fs::path &programs, const fs::path &source, const fs::path &site) {
    const fs::path master = site / "master", slave = site / "slave";
    const fs::path masterConfig = source / "src/core/master/src/main/resources/master/config";
    const fs::path slaveConfig = source / "src/core/slave/src/main/resources/slave/config";
    fs::create_directories(master / "plugins");
    fs::create_directories(slave / "site");
    fs::copy(masterConfig, master / "config", fs::copy_options::recursive);
    fs::copy(slaveConfig, slave / "config", fs::copy_options::recursive);
    const fs::path zipscript = source / "src/plugins/zipscript/zipscript-master/src/main/resources/master/config";
    fs::copy(zipscript, master / "config", fs::copy_options::recursive);
    configure(zipscript / "plugins/zipscript.conf.dist", master / "config/plugins/zipscript.conf",
            {{"sfvfirst.pathcheck", "/REL/*"}});
    for (const char *plugin : {"archive", "autofreespace", "autonuke", "dupecheck", "find", "jobs", "mirror", "nukefilter",
                               "raceleader", "request", "rulescheck", "sitebot", "speedtest", "statistics", "traffic", "trial", "tvmaze"}) {
        fs::copy(source / "src/plugins" / plugin / "src/main/resources/master/config", master / "config",
                 fs::copy_options::recursive | fs::copy_options::skip_existing);
    }
    fs::copy(source / "src/plugins/srr/srr-master/src/main/resources/master/config", master / "config",
             fs::copy_options::recursive | fs::copy_options::skip_existing);
    write(master / "config/plugins/srr.conf", "section.1=SR\nbuild.delay.seconds=0\nsamples.enabled=true\n");
    fs::copy(source / "src/plugins/imdb/imdb-master/src/main/resources/master/config", master / "config",
             fs::copy_options::recursive | fs::copy_options::skip_existing);
    WebSite web;
    const std::string webUrl = "http://127.0.0.1:" + std::to_string(web.port);
    fs::copy(source / "src/plugins/speedtest-net/speedtest-net-master/src/main/resources/master/config", master / "config",
             fs::copy_options::recursive | fs::copy_options::skip_existing);
    write(master / "config/plugins/speedtest.net.conf", "url.servers=" + webUrl + "/servers\n");
    write(master / "config/plugins/speedtest.conf", "path.1=/SPEED/\n");
    write(master / "config/plugins/imdb.conf", "race.section.1=MV\nimdbbar.enabled=true\ndelay.start=0\ndelay.end=1\n"
            "url.base=" + webUrl + "\n");
    write(master / "config/plugins/tvmaze.conf", "race.section.1=TV\ntvmazebar.enabled=true\ndelay.start=0\n"
            "delay.end=1\ntimezone=-05:00\nurl.api=" + webUrl + "\n");
    fs::copy(source / "src/plugins/mediainfo/mediainfo-master/src/main/resources/master/config", master / "config",
             fs::copy_options::recursive | fs::copy_options::skip_existing);
    write(master / "config/plugins/mediainfo.conf", "extensions=mkv\nmediabar.enabled=true\n"
            "ME.audio.lang.allowed=German;eng\nME.audio.lang.unknown=nuke\naudio.lang.exempt.dirnames.regex=.*-OK\n");
    // A mediainfo whose answer is the file itself
    fs::create_directories(site / "bin");
    write(site / "bin/mediainfo", "#!/bin/sh\n[ \"$1\" = --version ] || cat \"$1\"\n");
    fs::permissions(site / "bin/mediainfo", fs::perms::owner_all);
    setenv("PATH", ((site / "bin").string() + ":" + getenv("PATH")).c_str(), 1);
    write(master / "config/plugins/autonuke.conf", "debug=false\ninterval=1\nexclude.sections=NEW\n"
            "1.type=Incomplete\n1.section=AN\n1.minage=0\n1.nuke.delay=0\n1.subdirs=^CD.$\n1.nuke.mult=3\n"
            "2.type=Empty\n2.section=AN\n2.minage=0\n");
    write(master / "config/plugins/autofreespace.conf", "cycleTime=2s\nmode=date\nannounce.only=false\n"
            "1.path=/AF/*\n1.wipeAfter=0\nexcluded.file.1=keep\nexcluded.file.2=f\n2.path=/\n2.wipeAfter=0\n");
    write(master / "config/plugins/nukefilter.conf", "nuke.exempt.dirnames.regex=(?i)sample;proof\nglobal.nuke.delay=1\n"
            "global.filter.string=bad.film~5\n1.section=NF\n1.nuke.delay=1\n1.filter.year=1970-1979~4;1995~4\n"
            "1.enforce.year=2000-2100;1970\n1.filter.group=badgrp\n1.enforce.group=GRP;BADGRP\n"
            "1.enforce.group.nukex=7\n");
    write(master / "config/plugins/links.conf", "1.type=NFOMissing\n1.dirname=/NONFO\n1.linkname=${section}-${dirname}\n"
            "1.section=LK\n1.addparentdir=^CD\\\\d$\n1.exclude=.*/CD\\\\d\n2.type=SFVIncomplete\n2.dirname=%\n2.section=LK\n"
            "2.linkname=(incomplete)-${dirname}\n2.addparentdir=^CD\\\\d$\n3.type=LatestDir\n3.dirname=/LATEST\n"
            "3.section=LK\n3.linkname=${dirname}\n3.exclude=CD\\\\d\n"
            "4.type=SORTED\n4.sortby=language\n4.dirname=/BYLANG\n4.section=ME\n4.linkname=${dirname}\n");
    write(master / "config/plugins/request.conf", "request.dirpath=/REQUESTS\nrequest.createpath=true\nrequest.weekmax=2\n"
            "request.deny.1=^not\\\\.\nreqfilled.minsize=1KB\n");
    write(master / "config/plugins/archive.conf", "cycletime=1s\n1.type=MoveReleaseToSpecificFolder\n1.section=AR\n"
            "1.archiveregex=(?i).*S\\\\d+E\\\\d+.*\n1.repeat=5\n1.todirectory=/ARC\n"
            "1.todirectorytype=rls:${rls}/${rls}.Season.${season}\n2.type=MoveReleaseToSpecificSlaves\n2.section=AR\n"
            "2.archiveregex=^slave.*\n2.numofslaves=1\n2.slavename.1=s2\n2.todirectory=/ARC\n");
    write(master / "config/plugins/rulescheck.conf", "enabled=true\nruleset.1=films.rules\nruleset.2=gone.rules\n");
    write(master / "config/plugins/rulescheck/films.rules", FILM_RULES);
    write(master / "config/plugins/latestdir.conf", "maxcount=2\n");
    write(master / "config/plugins/traffic.conf", "1.type=Ban\n1.name=ban\n1.reason=Be faster\n1.minspeed=50\n1.up=true\n"
            "1.include=/TR/ban\n1.perms=*\n2.type=Default\n2.name=limit\n2.maxspeed=100\n2.up=true\n2.include=/TR\n"
            "2.perms=*\n3.type=Default\n3.name=slow\n3.minspeed=50\n3.up=true\n3.include=/TR/slow\n3.perms=*\n");
    write(master / "config/plugins/trial.conf", "1.type=TopTrial\n1.name=Test\n1.period=1\n1.perms==trial\n1.keep=1\n"
            "1.pass=chgrp trial member\n1.fail=delete\n");
    write(master / "config/commands/ftp/trial.conf",
            "SITE ENDMONTH {\n    class TrialManagerCommands\n    method doTEST\n    perms =siteop\n}\n");
    write(master / "config/plugins/jobs.conf", "sleepSeconds=1\n");
    write(master / "config/plugins/mirror.conf", "1.nbrOfMirrors=2\n1.path1=/pre/.*\n1.excludePath1=.*\\\\.nfo\n");
    writeKeystore(master / "config/drftpd.key");
    writeKeystore(slave / "config/drftpd.key");
    const std::string slavePort = std::to_string(freePort());
    const int port = freePort();
    configure(masterConfig / "master.conf.dist", master / "config/master.conf",
            {{"master.port", std::to_string(port)}, {"master.bindport", slavePort}});
    configure(slaveConfig / "slave.conf.dist", slave / "config/slave.conf",
            {{"slave.name", "s1"}, {"master.host", "127.0.0.1"}, {"master.bindport", slavePort}});
    const fs::path second = site / "slave2";
    fs::create_directories(second / "site/pre/rel");
    fs::copy(slave / "config", second / "config", fs::copy_options::recursive);
    configure(slaveConfig / "slave.conf.dist", second / "config/slave.conf",
            {{"slave.name", "s2"}, {"master.host", "127.0.0.1"}, {"master.bindport", slavePort}});

    IrcServer irc;
    write(master / "config/plugins/irc.conf", "activated=true\nbot.name=bot\nnick=drbot\nname=drbot\nuser=drbot\n"
            "server.1.host=127.0.0.1\nserver.1.port=" + std::to_string(irc.port) + "\nserver.1.use_ssl=false\n"
            "message.sendDelay=1\nchannel.1=#site\nchannel.1.perms=*\nchannel.autojoin=true\n"
            "command.trigger=!\nblowfish.enable=false\n");
    write(master / "config/plugins/sysop.conf", "CLIENT=0\n");

    // The plugin, as its documentation says
    fs::copy(programs / "plugins/example.so", master / "plugins/example.so");
    fs::create_directories(master / "config/plugins");
    write(master / "config/plugins.conf", "plugin.1=example\n");
    write(master / "config/plugins/example.conf", "refused=.exe .tmp\n");
    write(master / "config/commands/ftp/example.conf",
            "SITE UPLOADS {\n    handler example.uploads\n    perms *\n    help Shows uploads.\n"
            "    help.specific SITE UPLOADS [<directory>]\n}\n");

    const std::string masterProgram = programs / "drftpd-master", slaveProgram = programs / "drftpd-slave";
    auto listens = [&] {
        try {
            Client client(port);
            return true;
        } catch (const std::exception &) {
            return false;
        }
    };
    std::string answer;
    auto online = [&answer](Client &ftp) {
        std::string data = "x";
        answer = ftp.transfer("STOR /probe", data, true);
        ftp.command("DELE /probe");
        return answer.starts_with("226");
    };
    {
        Program running(masterProgram, master);
        if (!waitFor(listens)) {
            throw std::runtime_error("the master does not start:\n" + running.output());
        }
        {
            Client open(port);
            CHECK(!open.login("drftpd", "drftpd")); // perms.conf wants TLS
        }
        Client ftp(port);
        ftp.secure();
        CHECK(ftp.login("drftpd", "drftpd"));
        CHECK_EQUAL(ftp.command("SITE ADDSLAVE s1").substr(0, 3), "200");
        CHECK_EQUAL(ftp.command("SITE SLAVE s1 ADDMASK *@127.0.0.1").substr(0, 3), "200");
        Program slaveRunning(slaveProgram, slave);
        if (!waitFor([&] { return online(ftp); })) {
            throw std::runtime_error("the slave does not come online: " + answer + "\n" + "\n" + slaveRunning.output() + running.output());
        }
        testFiles(ftp);
        testUsers(ftp, port);
        testNukes(ftp);
        testAutoNuke(ftp);
        testNukeFilter(ftp);
        testAutoFreeSpace(ftp);
        testLinks(ftp);
        testRequests(ftp, port);
        testArchive(ftp);
        testSrr(ftp, master);
        testMediaInfo(ftp, slave);
        testLookups(ftp);
        testSpeedTests(ftp);
        testRulesCheck(ftp, master / "config/plugins/rulescheck/films.rules");
        testTraffic(ftp, port);
        testTrial(ftp);
        testStatus(ftp);
        testDoctor(ftp);
        testMirror(ftp, slaveProgram, second, master / "config/plugins/archive.conf");
        testFind(ftp, port);
        testAccountRules(ftp, port);
        testPlugin(ftp, master / "config");
        testZipscript(ftp);
        testSitebot(ftp, irc, port);
        testDupeCheck(ftp, master / "config");
        CHECK_EQUAL(running.end(SIGTERM), 0);
    }
    { // all of it is still there
        write(slave / "site/dir/new", "12345");
        Program running(masterProgram, master);
        CHECK(waitFor(listens));
        CHECK(fs::exists(master / "userdata/backup-6.0.txt")); // of the first start, which had nothing to copy
        CHECK(!contains(running.output(), "First start with this data"));
        Client ftp(port);
        ftp.secure();
        CHECK(ftp.login("bob", "ABcd1efgh!"));
        CHECK_EQUAL(ftp.command("SIZE /dir/renamed"), "213 300000");
        CHECK_EQUAL(ftp.command("SITE UPLOADS /dir"), "200 /dir: 4 uploads");
        std::string listing;
        CHECK(ftp.transfer("LIST /REL/one", listing, false).starts_with("226")); // the slave is not there yet
        CHECK(contains(listing, "2 of 2 files") && contains(listing, "1.r00"));
        Program slaveRunning(slaveProgram, slave);
        CHECK(waitFor([&] { return ftp.command("SIZE /dir/new") == "213 5"; }));
        CHECK(waitFor([&] { return online(ftp); }));
        std::string data;
        CHECK_EQUAL(ftp.transfer("RETR /dir/new", data, false), "550 Not enough credits");
        Client siteop(port);
        siteop.secure();
        CHECK(siteop.login("drftpd", "drftpd"));
        CHECK_EQUAL(siteop.command("SITE GIVE bob 1MB").substr(0, 3), "200");
        CHECK_EQUAL(ftp.transfer("RETR /dir/new", data, false).substr(0, 3), "226");
        CHECK_EQUAL(data, "12345");
        CHECK_EQUAL(running.end(SIGTERM), 0);
    }
    { // a plugin that can not be loaded stops the start
        write(master / "plugins/broken.so", "not a library");
        write(master / "config/plugins.conf", "plugin.1=example\nplugin.2=broken\n");
        fs::remove(master / "out.txt");
        Program running(masterProgram, master);
        CHECK_EQUAL(running.end(0), 1);
        CHECK(contains(running.output(), "broken"));
    }
}

} // namespace

/** site_test <directory of the programs> <root of the source> */
int main(int argc, char **argv) {
    if (argc != 3) {
        return 2;
    }
    signal(SIGPIPE, SIG_IGN); // SSL_write
    char directory[] = "/tmp/drftpd-site-XXXXXX";
    if (!mkdtemp(directory)) {
        return 2;
    }
    try {
        test(fs::absolute(argv[1]), fs::absolute(argv[2]), directory);
    } catch (const std::exception &e) {
        std::cerr << e.what() << "\n";
        failures++;
    }
    std::cout << checks << " checks, " << failures << " failed\n";
    if (failures) {
        std::cout << "The site is in " << directory << "\n";
        return 1;
    }
    fs::remove_all(directory);
    return 0;
}
