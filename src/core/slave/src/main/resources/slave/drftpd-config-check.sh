#!/bin/sh
#
# This file is part of DrFTPD, Distributed FTP Daemon.
#
# DrFTPD is free software; you can redistribute it and/or
# modify it under the terms of the GNU General Public License
# as published by the Free Software Foundation; either version 3
# of the License, or (at your option) any later version.
#
# DrFTPD is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.

# Compares your own configuration files with the .dist files of the installed version, and lists the commands
# and settings that yours miss. Run it after an upgrade, before the start. Reads only, changes nothing.
# Usage: ./drftpd-config-check.sh [config directory]
# See "Settings missing after an upgrade" in UPGRADING.txt.

# relative paths are meant from the current directory, java runs in the directory of this script
HERE=$(pwd)
COUNT=$#
while [ "$COUNT" -gt 0 ]; do
    ARG=$1
    shift
    case $ARG in
        /* | -*) ;;
        *) ARG=$HERE/$ARG ;;
    esac
    set -- "$@" "$ARG"
    COUNT=$((COUNT - 1))
done
cd "$(dirname "$0")" || exit 1

JAVA=java
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA=$JAVA_HOME/bin/java
fi
exec "$JAVA" -classpath "lib/*:build/*" org.drftpd.common.util.ConfigUpgradeCheck "$@"
