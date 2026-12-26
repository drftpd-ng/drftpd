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
#include "systeminfo.h"

#include "util.h"

#include <chrono>
#include <cstdlib>
#include <fstream>
#include <mutex>
#include <sstream>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/utsname.h>
#include <thread>
#include <unistd.h>
#ifdef __APPLE__
#include <sys/sysctl.h>
#endif

namespace drftpd {

static const auto STARTED = Clock::now();

namespace {
/** Two samples give a load. */
struct CpuSample {
    int64_t busy = 0, total = 0; // of the machine, in ticks; 0 where it is not known
    double process = 0;          // seconds of this process
    Clock::time_point at = Clock::now();
};
} // namespace

static CpuSample sampleCpu() {
    CpuSample s;
    std::ifstream stat("/proc/stat");
    std::string label;
    if (stat >> label && label == "cpu") {
        int64_t value;
        for (int i = 0; i < 8 && stat >> value; i++) { // user nice system idle iowait irq softirq steal
            s.total += value;
            s.busy += i == 3 || i == 4 ? 0 : value;
        }
    }
    rusage usage{};
    getrusage(RUSAGE_SELF, &usage);
    s.process = double(usage.ru_utime.tv_sec + usage.ru_stime.tv_sec)
            + double(usage.ru_utime.tv_usec + usage.ru_stime.tv_usec) / 1e6;
    return s;
}

static std::mutex sampleMutex;
static CpuSample lastSample;
static double lastCpuLoad = -1, lastProcessCpuLoad = -1;

void primeSystemInfo() {
    std::lock_guard lock(sampleMutex);
    lastSample = sampleCpu();
}

static void readMemory(SystemInfo &info) {
#ifdef __APPLE__
    int64_t total = 0;
    size_t size = sizeof total;
    if (sysctlbyname("hw.memsize", &total, &size, nullptr, 0) == 0) {
        info.totalMemory = total;
    }
#else
    std::ifstream meminfo("/proc/meminfo");
    std::string line;
    int64_t free = -1;
    while (std::getline(meminfo, line)) {
        std::istringstream in(line);
        std::string key;
        int64_t kilobytes;
        if (!(in >> key >> kilobytes)) {
            continue;
        }
        int64_t bytes = kilobytes * 1024;
        if (key == "MemTotal:") {
            info.totalMemory = bytes;
        } else if (key == "MemFree:") {
            free = bytes;
        } else if (key == "MemAvailable:") {
            info.freeMemory = bytes;
        } else if (key == "SwapTotal:") {
            info.totalSwap = bytes;
        } else if (key == "SwapFree:") {
            info.freeSwap = bytes;
        }
    }
    if (info.freeMemory < 0) {
        info.freeMemory = free;
    }
    std::ifstream statm("/proc/self/statm");
    int64_t size, resident;
    if (statm >> size >> resident) {
        info.memoryUsed = resident * sysconf(_SC_PAGESIZE);
    }
#endif
}

SystemInfo collectSystemInfo() {
    SystemInfo info;
    info.version = displayVersion();
    utsname name{};
    if (uname(&name) == 0) {
        info.osName = name.sysname;
        info.osVersion = name.release;
        info.osArch = name.machine;
    }
    info.processors = int32_t(std::thread::hardware_concurrency());
    double load[1];
    if (getloadavg(load, 1) == 1) {
        info.loadAverage = load[0];
    }
    {
        std::lock_guard lock(sampleMutex);
        CpuSample now = sampleCpu();
        double seconds = std::chrono::duration<double>(now.at - lastSample.at).count();
        if (seconds > 0.5 || lastProcessCpuLoad < 0) { // less time says little
            if (now.total > lastSample.total) {
                lastCpuLoad = double(now.busy - lastSample.busy) / double(now.total - lastSample.total);
            }
            if (seconds > 0 && info.processors > 0) {
                lastProcessCpuLoad = (now.process - lastSample.process) / seconds / info.processors;
            }
            lastSample = now;
        }
        info.cpuLoad = lastCpuLoad;
        info.processCpuLoad = lastProcessCpuLoad;
    }
    readMemory(info);
    info.uptime = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - STARTED).count();
    return info;
}

SystemInfo::Root rootInfo(const std::string &path) {
    SystemInfo::Root root;
    root.path = path;
    struct stat file;
    struct statvfs space;
    if (stat(path.c_str(), &file) == 0 && statvfs(path.c_str(), &space) == 0 && space.f_blocks > 0) {
        root.free = int64_t(space.f_bavail) * int64_t(space.f_frsize);
        root.total = int64_t(space.f_blocks) * int64_t(space.f_frsize);
        root.fsKey = "dev:" + std::to_string(file.st_dev);
    }
    return root;
}

} // namespace drftpd
