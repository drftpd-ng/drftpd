#!/bin/sh
#
# This file is part of DrFTPD, Distributed FTP Daemon.
#
# DrFTPD is free software; you can redistribute it and/or
# modify it under the terms of the GNU General Public License
# as published by the Free Software Foundation; either version 2
# of the License, or (at your option) any later version.
#
# DrFTPD is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with DrFTPD; if not, write to the Free Software
# Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.

# Tells what of a glftpd installation DrFTPD can take over. Reads only, changes nothing.
# Usage: ./drftpd-glftpd-check.sh <glftpd.conf> [glftpd directory]
# See "Moving from glftpd" in UPGRADING.txt.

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
exec "$JAVA" -classpath "lib/*:build/*" org.drftpd.master.glftpd.GlftpdCheck "$@"
