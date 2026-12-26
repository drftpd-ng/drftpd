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
#include "master.h"

#include "systeminfo.h"

#include <algorithm>
#include <bit>
#include <fstream>
#include <future>
#include <set>

/** SITE STATUS and the uptimes. */
namespace drftpd {

namespace {

constexpr const char *UNKNOWN = "N/A";
constexpr const char *MASTER = "master";

// ---- what a slave tells about its machine ----

java::ValuePtr objectIn(const java::ValuePtr &value, const std::string &field) {
    auto it = value->fields.find(field);
    return it == value->fields.end() ? nullptr : it->second;
}

std::string textIn(const java::ValuePtr &value, const std::string &field) {
    java::ValuePtr text = objectIn(value, field);
    return text && text->kind == java::Value::String ? text->text : "";
}

int64_t numberIn(const java::ValuePtr &value, const std::string &field) {
    auto it = value->numbers.find(field);
    return it == value->numbers.end() ? -1 : it->second;
}

double realIn(const java::ValuePtr &value, const std::string &field) {
    auto it = value->numbers.find(field);
    return it == value->numbers.end() ? -1 : std::bit_cast<double>(it->second);
}

struct Machine {
    SystemInfo info;
    std::string vendor;       // of the JVM
    int64_t memoryLimit = -1; // of the JVM

    /** The file systems of the roots, each one once. */
    std::vector<SystemInfo::Root> fileSystems() const {
        std::vector<SystemInfo::Root> all;
        std::set<std::string> seen;
        for (const SystemInfo::Root &root : info.roots) {
            if (root.total >= 0 && (root.fsKey.empty() || seen.insert(root.fsKey).second)) {
                all.push_back(root);
            }
        }
        return all;
    }
};

Machine machineOf(const java::ValuePtr &value) {
    Machine machine;
    if (!value) {
        throw SlaveFailure(SlaveFailure::Failed, "no answer");
    }
    SystemInfo &info = machine.info;
    info.osName = textIn(value, "_osName");
    info.osVersion = textIn(value, "_osVersion");
    info.osArch = textIn(value, "_osArch");
    info.runtime = textIn(value, "_javaVersion");
    info.version = textIn(value, "_drftpdVersion");
    info.processors = int32_t(numberIn(value, "_availableProcessors"));
    info.loadAverage = realIn(value, "_systemLoadAverage");
    info.cpuLoad = realIn(value, "_systemCpuLoad");
    info.processCpuLoad = realIn(value, "_processCpuLoad");
    info.totalMemory = numberIn(value, "_totalMemory");
    info.freeMemory = numberIn(value, "_freeMemory");
    info.totalSwap = numberIn(value, "_totalSwap");
    info.freeSwap = numberIn(value, "_freeSwap");
    info.memoryUsed = numberIn(value, "_heapUsed");
    info.uptime = numberIn(value, "_processUptime");
    machine.vendor = textIn(value, "_javaVendor");
    machine.memoryLimit = numberIn(value, "_heapMax");
    java::ValuePtr roots = objectIn(value, "_roots");
    while (roots && roots->items.empty()) { // an unmodifiable list has the real one in a field
        java::ValuePtr inner = objectIn(roots, "list");
        roots = inner ? inner : objectIn(roots, "c");
    }
    if (roots) {
        for (const java::ValuePtr &root : roots->items) {
            if (root && root->kind == java::Value::Object) {
                info.roots.push_back({textIn(root, "_path"), numberIn(root, "_free"), numberIn(root, "_total"),
                                      textIn(root, "_fsKey")});
            }
        }
    }
    return machine;
}

Machine thisMachine() {
    Machine machine{collectSystemInfo(), "", -1};
    machine.info.runtime = "none (C++ master)";
    machine.info.roots.push_back(rootInfo("userdata"));
    return machine;
}

// ---- as text ----

/** The text of a slave, short and without control characters. */
std::string shown(const std::string &text, size_t most = 128) {
    std::string result;
    for (char c : text) {
        if (result.size() == most) {
            while (!result.empty() && (result.back() & 0xc0) == 0x80) { // not a part of a character
                result.pop_back();
            }
            break;
        }
        result += static_cast<unsigned char>(c) < 32 || c == 127 ? '?' : c;
    }
    result = trim(result);
    return result.empty() ? UNKNOWN : result;
}

std::string bytesText(int64_t bytes) {
    return bytes < 0 ? UNKNOWN : formatBytes(bytes);
}

std::string printed(const char *format, double value) {
    char text[64];
    snprintf(text, sizeof text, format, value);
    return text;
}

std::string percentText(double ratio) {
    return ratio >= 0 ? printed("%.1f%%", ratio * 100) : UNKNOWN; // not for NaN either
}

std::string percentText(int64_t part, int64_t total) {
    return part < 0 || total <= 0 ? UNKNOWN : percentText(double(part) / double(total));
}

int64_t used(int64_t total, int64_t free) {
    return total < 0 || free < 0 ? -1 : std::max<int64_t>(0, total - free);
}

std::string uptimeText(int64_t millis) {
    if (millis < 0) {
        return UNKNOWN;
    }
    int64_t seconds = millis / 1000, minutes = seconds / 60, hours = minutes / 60, days = hours / 24;
    auto text = [](int64_t number, const char *unit) { return std::to_string(number) + unit; };
    return days ? text(days, "d ") + text(hours % 24, "h ") + text(minutes % 60, "m")
            : hours ? text(hours, "h ") + text(minutes % 60, "m")
            : minutes ? text(minutes, "m ") + text(seconds % 60, "s") : text(seconds, "s");
}

Values valuesOf(const std::string &name, const Machine &machine) {
    const SystemInfo &info = machine.info;
    std::vector<SystemInfo::Root> fileSystems = machine.fileSystems();
    int64_t total = -1, free = -1;
    for (const SystemInfo::Root &root : fileSystems) {
        total = std::max<int64_t>(total, 0) + root.total;
        free = root.free < 0 ? free : std::max<int64_t>(free, 0) + root.free;
    }
    int64_t usedMemory = used(info.totalMemory, info.freeMemory);
    return {{"hw.name", name}, {"hw.os", shown(info.osName)}, {"hw.os.arch", shown(info.osArch)},
            {"hw.cores", info.processors < 0 ? UNKNOWN : std::to_string(info.processors)},
            {"hw.cpu", percentText(info.cpuLoad)}, {"hw.ram.used", bytesText(usedMemory)},
            {"hw.ram.total", bytesText(info.totalMemory)}, {"hw.ram.percent", percentText(usedMemory, info.totalMemory)},
            {"hw.disk.used", bytesText(used(total, free))}, {"hw.disk.total", bytesText(total)},
            {"hw.disk.percent", percentText(used(total, free), total)},
            {"hw.filesystems", std::to_string(fileSystems.size())}, {"hw.version", shown(info.version)},
            {"hw.os.version", shown(info.osVersion)},
            {"hw.loadavg", info.loadAverage < 0 ? UNKNOWN : printed("%.2f", info.loadAverage)},
            {"hw.cpu.process", percentText(info.processCpuLoad)}, {"hw.ram.free", bytesText(info.freeMemory)},
            {"hw.swap.used", bytesText(used(info.totalSwap, info.freeSwap))}, {"hw.swap.free", bytesText(info.freeSwap)},
            {"hw.swap.total", bytesText(info.totalSwap)}, {"hw.java.version", shown(info.runtime)},
            {"hw.java.vendor", shown(machine.vendor)}, {"hw.heap.used", bytesText(info.memoryUsed)},
            {"hw.heap.max", bytesText(machine.memoryLimit)}, {"hw.uptime", uptimeText(info.uptime)},
            {"hw.disk.free", bytesText(free)}, {"hw.roots", std::to_string(info.roots.size())}};
}

/** The key of the text that says why there is no answer. */
std::string keyOf(const std::exception_ptr &error) {
    try {
        std::rethrow_exception(error);
    } catch (const SlaveUnavailable &) {
        return "status.hw.offline";
    } catch (const SlaveFailure &e) {
        return e.kind == SlaveFailure::Unsupported ? "status.hw.unsupported"
                : e.kind == SlaveFailure::TimedOut ? "status.hw.timeout" : "status.hw.error";
    } catch (const std::exception &e) {
        logError(std::string("No information about a slave: ") + e.what());
        return "status.hw.error";
    }
}

// ---- the commands ----

void addSummary(Call &call, Reply &reply) {
    std::vector<std::pair<std::string, std::future<Machine>>> answers;
    for (const SlavePtr &slave : call.master.slaves.all()) {
        answers.emplace_back(slave->name(),
                             std::async(std::launch::async, [slave] { return machineOf(slave->systemInfo()); }));
    }
    reply.add(call.session.text("status.hw.summary", valuesOf(MASTER, thisMachine())));
    for (auto &[name, answer] : answers) {
        try {
            reply.add(call.session.text("status.hw.summary", valuesOf(name, answer.get())));
        } catch (const std::exception &) {
            reply.add(call.session.text(keyOf(std::current_exception()), {{"hw.name", name}}));
        }
    }
}

void addDetails(Call &call, Reply &reply, const std::string &target) {
    std::string name = MASTER;
    Machine machine;
    if (equalsIgnoreCase(target, MASTER)) {
        machine = thisMachine();
    } else {
        SlavePtr slave = call.master.slaves.find(target);
        if (!slave) {
            reply.add(call.session.text("status.hw.notfound", {{"hw.name", target}}));
            return;
        }
        name = slave->name();
        try {
            machine = machineOf(slave->systemInfo());
        } catch (const std::exception &) {
            reply.add(call.session.text(keyOf(std::current_exception()), {{"hw.name", name}}));
            return;
        }
    }
    Values values = valuesOf(name, machine);
    for (const char *part : {"header", "os", "cpu", "memory", "jvm", "disks"}) {
        if (part == std::string("jvm") && machine.vendor.empty()) { // DrFTPD in C++
            reply.add("Program: " + values["hw.heap.used"] + " of memory, running for " + values["hw.uptime"]);
        } else {
            reply.add(call.session.text(std::string("status.hw.detail.") + part, values));
        }
    }
    int index = 0;
    for (const SystemInfo::Root &root : machine.info.roots) {
        reply.add(call.session.text("status.hw.detail.root", {{"hw.name", name},
                {"hw.root.index", std::to_string(++index)}, {"hw.root.label", shown(root.path, 256)},
                {"hw.root.used", bytesText(used(root.total, root.free))}, {"hw.root.free", bytesText(root.free)},
                {"hw.root.total", bytesText(root.total)},
                {"hw.root.percent", percentText(used(root.total, root.free), root.total)}}));
    }
}

/** "[::1]:21, 10.0.0.1:21" */
std::string listenText(const BindAddresses &bind, const std::string &port) {
    std::string text;
    for (const Address &address : bind.addresses()) {
        text += (text.empty() ? "" : ", ") + (address.isV6() ? "[" + address.text() + "]" : address.text()) + ":" + port;
    }
    return text.empty() ? "all interfaces, port " + port : text;
}

void addNetwork(Call &call, Reply &reply) {
    auto config = call.master.config();
    std::vector<SlavePtr> slaves = call.master.slaves.all();
    auto online = std::count_if(slaves.begin(), slaves.end(), [](const SlavePtr &slave) { return slave->isOnline(); });
    std::string port = config->get("master.port", "?"), slavePort = config->get("master.bindport", "?");
    const BindAddresses &own = call.master.addresses(), &forSlaves = call.master.slaves.addresses();
    Values values{{"net.port", port}, {"net.slaveport", slavePort}, {"net.bindip", own.text()},
            {"net.slavebindip", forSlaves.text()}, {"net.databindip", call.master.dataAddresses().text()},
            {"net.listen", listenText(own, port)}, {"net.slavelisten", listenText(forSlaves, slavePort)},
            {"net.slaves.online", std::to_string(online)}, {"net.slaves.total", std::to_string(slaves.size())}};
    reply.add(call.session.text("status.netinfo", values));
    reply.add(call.session.text("status.slavelistener", values));
}

void addSlaves(Call &call, Reply &reply) {
    for (const SlavePtr &slave : call.master.slaves.all()) {
        bool isOnline = slave->isOnline();
        std::string tls = slave->tlsText(); // "TLSv1.3 TLS_AES_256_GCM_SHA384"
        size_t space = tls.find(' ');
        reply.add(call.session.text(isOnline ? "status.slaveinfo" : "status.slaveinfo.offline",
                {{"slave.name", slave->name()}, {"slave.online", isOnline ? "Online" : "Offline"},
                 {"slave.address", slave->address()}, {"slave.tls.protocol", tls.substr(0, space)},
                 {"slave.tls.cipher", space == std::string::npos ? "" : tls.substr(space + 1)}}));
    }
}

std::string threadCount() {
    std::ifstream status("/proc/self/status");
    for (std::string line; std::getline(status, line);) {
        if (line.starts_with("Threads:")) {
            return trim(line.substr(8));
        }
    }
    return UNKNOWN;
}

Reply status(Call &call) {
    std::string argument = call.required();
    std::replace(argument.begin(), argument.end(), ',', ' ');
    std::vector<std::string> words;
    for (const std::string &word : split(argument, ' ')) {
        if (!word.empty()) {
            words.push_back(word);
        }
    }
    static const std::set<std::string> PARTS{"os", "vm", "memory", "classes", "threads", "gc", "cm", "cpu", "network",
            "slaves", "hardware", "hw", "all"};
    Reply reply = replies::ok();
    std::optional<std::string> target; // of "hardware <name>"
    std::set<std::string> done;
    std::vector<std::string> parts;
    for (size_t i = 0; i < words.size(); i++) {
        std::string part = lowerCase(words[i]);
        part = part == "hw" ? "hardware" : part;
        if (part == "hardware" && i + 1 < words.size() && !PARTS.count(lowerCase(words[i + 1]))) {
            target = words[++i];
        }
        if (part == "all") {
            for (const char *each : {"os", "memory", "threads", "cpu", "network"}) {
                parts.push_back(each);
            }
        } else {
            parts.push_back(part);
        }
    }
    SystemInfo info = collectSystemInfo();
    for (const std::string &part : parts) {
        if (!done.insert(part).second) {
            continue;
        }
        if (part == "os") {
            reply.add(call.session.text("status.osinfo", {{"os.name", info.osName}, {"os.version", info.osVersion},
                                                          {"os.arch", info.osArch}}));
        } else if (part == "memory") {
            reply.add("Memory: " + bytesText(info.memoryUsed) + " used.");
        } else if (part == "threads") {
            reply.add("Threads running: " + threadCount() + ".");
        } else if (part == "vm" || part == "classes" || part == "gc" || part == "cm") {
            reply.add("There is no " + part + " information, this master does not run on Java.");
        } else if (part == "cpu") {
            reply.add(call.session.text("status.cpuinfo", {{"cpu.arch", info.osArch},
                    {"cpu.cores", std::to_string(info.processors)},
                    {"cpu.load", info.loadAverage < 0 ? UNKNOWN : printed("%.2f", info.loadAverage)}}));
        } else if (part == "network") {
            addNetwork(call, reply);
        } else if (part == "slaves") {
            addSlaves(call, reply);
        } else if (part == "hardware" && target) {
            addDetails(call, reply, *target);
        } else if (part == "hardware") {
            addSummary(call, reply);
        }
    }
    return reply;
}

std::string slaveUptime(Call &call, const Slave &slave) {
    int64_t since = slave.availableSince();
    return since == 0 ? call.session.text("status.slave.offline", {{"slave", slave.name()}})
            : call.session.text("status.slave.uptime",
                                {{"slave", slave.name()}, {"uptime", formatDuration(nowMillis() - since)}});
}

} // namespace

void addStatusCommands(Commands &commands) {
    commands.add("ServerStatus.doStatus", status);
    commands.add("ServerStatus.doMasterUptime", [](Call &call) {
        return Reply(200, call.session.text("status.master.uptime",
                                            {{"uptime", formatDuration(collectSystemInfo().uptime)}}));
    });
    commands.add("ServerStatus.doSlaveUptime", [](Call &call) {
        SlavePtr slave = call.master.slaves.find(call.required());
        return replies::ok().add(slave ? slaveUptime(call, *slave)
                                       : call.session.text("status.slave.notfound", {{"slave", call.argument}}));
    });
    commands.add("ServerStatus.doSlavesUptime", [](Call &call) {
        Reply reply = replies::ok();
        for (const SlavePtr &slave : call.master.slaves.all()) {
            reply.add(slaveUptime(call, *slave));
        }
        return reply;
    });
}

} // namespace drftpd
