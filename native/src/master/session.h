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

#include "accounts.h"
#include "commands.h"
#include "slaves.h"
#include "text.h"

#include <atomic>
#include <deque>
#include <memory>
#include <mutex>

namespace drftpd {

/** What was agreed for the next data connection of a client, from PRET, PASV, PORT, REST and so on. */
struct TransferPlan {
    enum Mode { None, Passive, Active } mode = None;
    std::string pretCommand, pretArgument; // empty without PRET
    std::string path;                      // of the file, when it is known already
    std::optional<std::pair<Address, uint16_t>> target; // Active
    Fd listener;                           // Passive, for a listing
    SlavePtr slave;                        // Passive, for a file
    std::shared_ptr<SlaveTransfer> transfer;
    int64_t position = 0;

    bool isForListing() const;
};

/**
 * The connection of an FTP client. It runs in a thread of its own. For a command that comes from somewhere else, such
 * as IRC, there is a Session without a connection.
 */
class Session {
public:
    struct Info { // for SITE WHO and the like
        uint64_t id = 0;
        std::string user; // empty before the login
        std::string address, command, directory;
        std::string client; // what CLNT said, or empty
        int64_t lastActive = 0;
        bool executing = false;
        Direction direction = Direction::Unknown;
        std::string file, slave;
        int64_t speed = 0, transferred = 0, elapsed = 0;
    };

    Session(Master &master, uint64_t id, Fd fd, const Address &from, bool isBouncer);
    virtual ~Session();

    void run();
    /** Ends it, from any thread. The message is for the client. */
    void stop(const std::string &message);
    Info info() const;

    // ---- the rest is for the commands, in the thread of the session ----

    Master &master;
    const uint64_t id;
    const bool isBouncer;

    // who it is
    std::string user() const;
    std::string claimedUser; // after USER, until the password is right
    void loggedIn(const std::string &name, const std::string &directory);
    void loggedOut() { setUser(""); }
    /** After SITE RENUSER, from any thread. */
    void userRenamed(const std::string &from, const std::string &to);
    /** After CLNT: the program of the user. Control characters and the $ of the theme are left out. */
    void setClient(const std::string &name);
    /** Its name once after each login, to tell it to others; else nothing. */
    std::string takeClient();
    std::optional<Address> clientAddress; // the real one, which a bouncer tells
    const Address address;                // of the other side
    std::string ident;
    std::string certificate;              // the fingerprint of the one that the client has shown
    bool loggedInWithCertificate = false, killGhosts = false;
    /** Closes the connection after the reply. */
    bool loginFailed = false;

    // where it is
    std::string directory() const;
    void changeDirectory(const std::string &path);

    // the control connection
    virtual bool isEncrypted() const { return _stream.isEncrypted(); }
    /** Sends the reply first. Throws NetError when it fails. */
    void startTls(const Reply &reply);
    void print(const Reply &reply);
    virtual void printText(const std::string &text); // lines that end with \r\n
    Address localAddress() const;
    const std::atomic<bool> &stopFlag() const { return _stopping; }

    // transfers
    TransferPlan plan;
    char type = 'A';
    bool encryptData = false, tlsClient = false; // PROT P, SSCN ON
    bool epsvAll = false, epsvAddress = false;
    std::string renameFrom;
    int dupeMode = 0; // SITE XDUPE
    void resetPlan();
    /** Waits for the end, and listens to the client: ABOR ends the transfer. The function runs twice a second. */
    void waitFor(const std::shared_ptr<SlaveTransfer> &transfer, const std::string &path,
                 const std::function<void()> &update);
    /** The command that is running gets no reply of its own then. */
    virtual bool isAborted() const { return _aborted; }
    /** For commands that take long: whether to stop, because of an ABOR or the end of the connection. */
    virtual bool shouldStop();
    /** For ABOR when no command of this session runs: IRC has a session for each command. */
    virtual void abortOthers() {}
    /** Those that the user can use here, for the help. */
    virtual std::shared_ptr<const CommandBlocks> commandBlocks() const;

    /** The values that the texts of the theme can use, about a user and in general. */
    static Values values(const std::optional<User> &user);
    std::string text(const std::string &key, Values more = {}) const;
    /** The same without the values of the user. */
    virtual std::string format(const std::string &key, const Values &values) const;

protected:
    Session(Master &master, uint64_t id, const std::string &user);

private:
    bool admit();
    void execute(const std::string &line);
    void setUser(const std::string &name);
    /** The next command; nothing when the connection ends. */
    std::optional<std::string> nextLine();
    /** Waits for something from the client, stop() or the other descriptor. */
    void waitForInput(int timeoutMillis, int otherFd = -1);
    void readInput();
    bool takeAbort(); // from the lines that have arrived
    void send(const std::string &bytes);
    void logClient(); // with the lock

    DataStream _stream;
    Fd _wake[2];
    std::atomic<bool> _stopping{false};
    bool _closed = false, _aborted = false, _afterReturn = false, _tooLong = false;
    std::string _input;
    std::deque<std::string> _lines;
    const size_t _maxLine;

    mutable std::mutex _mutex;
    std::string _user, _directory = "/", _command, _stopMessage, _transferPath;
    struct Client {
        std::string name, logged;
        int changes = 0; // in the log
        bool isTold = false;
    };
    Client _client;
    int64_t _lastActive;
    bool _executing = false;
    std::shared_ptr<SlaveTransfer> _transfer;
};

/** As it is sent: the lines, then the text. */
std::string formatReply(const Reply &reply);

} // namespace drftpd
