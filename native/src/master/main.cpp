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
#include "backup.h"
#include "master.h"
#include "systeminfo.h"

#include <csignal>
#include <cstdio>
#include <cstring>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>

using namespace drftpd;

/** Same start as the Java master: run it in the master's directory, with config/, userdata/ and logs/ in it. */
int main(int argc, char **argv) {
    if (argc > 1) {
        bool version = strcmp(argv[1], "--version") == 0;
        printf(version ? "%s\n"
                       : "%s master\nRun it in the directory that holds config/master.conf. Options: --version\n",
               displayVersion().c_str());
        return version ? 0 : 2;
    }
    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, [](int) { logReopen(); });
    // A thread of its own waits for these, all others leave them alone
    sigset_t endSignals;
    sigemptyset(&endSignals);
    sigaddset(&endSignals, SIGTERM);
    sigaddset(&endSignals, SIGINT);
    pthread_sigmask(SIG_BLOCK, &endSignals, nullptr);
    int code = 1;
    try {
        Properties p = Properties::loadConfig("master.conf");
        mkdir("logs", 0777);
        logOpen("logs/master.log", p.isTrue("log.debug", false) ? LogLevel::Debug : LogLevel::Info);
        logInfo(displayVersion() + " master starting (C++)");
        primeSystemInfo();
        backupBeforeFirstStart("userdata");
        Master master(p);
        master.start();
        std::thread waiting([&master, endSignals] {
            int number = 0;
            sigwait(&endSignals, &number);
            master.shutdown("Service shutdown");
        });
        master.run();
        kill(getpid(), SIGTERM); // ends the thread when the shutdown came from a user
        waiting.join();
        code = 0;
    } catch (const std::exception &e) {
        logError(std::string("Master stopping: ") + e.what());
    }
    logInfo("Master stopped");
    return code;
}
