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
#include "requests.h"

#include "javastream.h"

namespace drftpd::request {

using java::ClassDesc;

namespace {

const ClassDesc STRINGS{"[Ljava.lang.String;", -5921575005990323385LL, java::SERIALIZABLE, {}, nullptr};
const ClassDesc WITH_ARGUMENTS{"org.drftpd.common.network.AsyncCommandArgument", 2937803123798047158LL,
        java::SERIALIZABLE, {{'[', "_args", "[Ljava/lang/String;"}, {'L', "_index", "Ljava/lang/String;"},
                {'L', "_name", "Ljava/lang/String;"}}, nullptr};
const ClassDesc WITHOUT{"org.drftpd.common.network.AsyncCommand", 2801729705398184673LL, java::SERIALIZABLE, {},
        &WITH_ARGUMENTS};
const ClassDesc LIST{"java.util.ArrayList", 8683452581122892189LL, java::SERIALIZABLE | java::WRITE_METHOD,
        {{'I', "size", nullptr}}, nullptr};

} // namespace

std::string command(const std::string &index, const std::string &name, const std::vector<std::string> &args) {
    java::Writer w;
    w.object(args.empty() ? WITHOUT : WITH_ARGUMENTS);
    w.array(STRINGS, args.empty() ? 1 : int32_t(args.size())); // Java has an empty text for no arguments
    if (args.empty()) {
        w.string("");
    }
    for (const std::string &arg : args) {
        w.string(arg);
    }
    w.string(index);
    w.string(name);
    return w.finish();
}

std::string protocols(const std::vector<std::string> &names) {
    java::Writer w;
    w.object(LIST);
    w.int32(int32_t(names.size()));
    w.blockInt(int32_t(names.size()));
    for (const std::string &name : names) {
        w.string(name);
    }
    w.endBlockData();
    return w.finish();
}

} // namespace drftpd::request
