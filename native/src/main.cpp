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
#include "crc32.h"
#include "slave.h"

#include <csignal>
#include <cstdio>
#include <cstring>
#include <openssl/crypto.h>
#include <sys/stat.h>
#include <unistd.h>

using namespace drftpd;

/** Same start as the Java slave: run it in the slave's directory, with config/slave.conf and logs/ in it. */
int main(int argc, char **argv) {
    if (argc > 1) {
        bool version = strcmp(argv[1], "--version") == 0;
        printf(version ? "%s\n" : "%s slave\nRun it in the directory that holds config/slave.conf. Options: --version\n",
                displayVersion().c_str());
        return version ? 0 : 2;
    }
    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, [](int) { logReopen(); });
    int code = 1;
    try {
        Properties p = Properties::loadConfig("slave.conf");
        mkdir("logs", 0777);
        logOpen("logs/slave.log", p.isTrue("log.debug", false) ? LogLevel::Debug : LogLevel::Info);
        logInfo(displayVersion() + " slave starting (C++, " + OpenSSL_version(OPENSSL_VERSION_STRING) + ", CRC-32 with "
                + crc32Implementation() + ")");
        primeSystemInfo();
        static Slave slave(p);
        slave.run();
    } catch (const std::exception &e) {
        logError(std::string("Slave stopping: ") + e.what());
    }
    // Transfers may still run in other threads: end them all at once, without destroying what they use
    fflush(nullptr);
    _exit(code);
}
