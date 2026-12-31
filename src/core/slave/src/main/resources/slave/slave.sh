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
#

#######################################################################################################
#
# DrFTPD service example:
#
# Wrapper like: https://commons.apache.org/proper/commons-daemon/jsvc.html
#
# or
#
# Put the below unit into: ~/.config/systemd/user/drftpd-slave.service
#
# [Unit]
# Description=DrFTPD Slave
# After=network.target
# StartLimitIntervalSec=500
# StartLimitBurst=5
# #If disk is in fstab or systemd you can require them to be mounted before starting slave (optional)
# #Requires=mnt-ftp1.mount mnt-ftp2.mount
#
# [Service]
# Restart=always
# RestartSec=5s
# Type=simple
# UMask=007
# # Optional: raise the open files limit if you have many files or connections
# #LimitNOFILE=65536
# WorkingDirectory=/home/slaveusername/slave
# ExecStart=/home/slaveusername/slave/slave.sh
#
# [Install]
# WantedBy=default.target
#
#######################################################################################################
#
# As a system service (/etc/systemd/system/drftpd-slave.service, systemctl without --user)
# add "User=slaveusername" (and "Group=") to the [Service] section and use "WantedBy=multi-user.target".
# The script changes to its own directory, so WorkingDirectory is optional.
#
# systemctl daemon-reload --user
# systemctl enable --user drftpd-slave.service
# To start the slave: systemctl start --user drftpd-slave.service
# To stop the slave: systemctl stop --user drftpd-slave.service
#
#######################################################################################################

# JVM options (priority: slave.jvmoptions file > DRFTPD_JVM_OPTS variable > defaults below):
#  1. If the file slave.jvmoptions exists next to this script, it is passed to java as an
#     @argfile (one option per line, # starts a comment) INSTEAD of the defaults below.
#     Upgrades never overwrite it. Copy slave.jvmoptions.dist to start from an example.
#  2. Else, if the environment variable DRFTPD_JVM_OPTS is set and not empty, its value is
#     used INSTEAD of the defaults below (e.g. DRFTPD_JVM_OPTS="-Xms2G -Xmx2G -XX:+UseG1GC").
#  3. Else the defaults below are used.
# Recommended in a file or variable (not a default, as it changes what happens on OutOfMemoryError):
# -XX:+ExitOnOutOfMemoryError, so the JVM exits and a service manager can restart it.
#
# The java used is $JAVA_HOME/bin/java when it is new enough, else the first java found in the PATH.
# the first java found in the PATH.

# Minimum Java major version, keep in sync with <release> of maven-compiler-plugin in the root pom.xml.
MIN_JAVA=25

CLASSPATH="lib/*:build/*"
# Add JVM Options here however you see fit and please check if the max memory Xmx is good enough for your slave.
JVM_OPTS="-Djdk.tls.acknowledgeCloseNotify=true -Xms1G -Xmx1G -XX:+UseG1GC"
OPTIONS="-Dlog4j.configurationFile=config/log4j2-slave.xml"
PROGRAM="org.drftpd.slave.Slave"

# Run from the directory of this script (follows symlinks), whatever the current directory is.
SELF=$0
while [ -h "$SELF" ]; do
    LINK=$(readlink "$SELF") || break
    case $LINK in
        /*) SELF=$LINK ;;
        *) SELF=$(dirname "$SELF")/$LINK ;;
    esac
done
cd "$(dirname "$SELF")" || exit 1

# Stop when lib and build hold two versions of the same jar, as after copying a new version over an old
# one: java loads every jar it finds there, so the old version (or a mix of both) would run.
# Other libraries are not checked: a clean build can hold two versions of some of them.
SEEN=" "
MIXED=" "
for JAR in lib/drftpd-*.jar build/drftpd-*.jar lib/lucene-*.jar lib/json-io-*.jar; do
    [ -f "$JAR" ] || continue
    NAME=${JAR##*/}
    BASE=${NAME%%-[0-9]*}
    case $SEEN in
        *" $NAME "*) ;;
        *" $BASE:"*) MIXED="$MIXED$BASE " ;;
    esac
    SEEN="$SEEN$BASE: $NAME "
done
if [ "$MIXED" != " " ]; then
    echo "ERROR: lib and build hold jars of two versions, probably an upgrade copied over the old version:" >&2
    for JAR in lib/drftpd-*.jar build/drftpd-*.jar lib/lucene-*.jar lib/json-io-*.jar; do
        [ -f "$JAR" ] || continue
        NAME=${JAR##*/}
        case $MIXED in
            *" ${NAME%%-[0-9]*} "*) echo "  $JAR" >&2 ;;
        esac
    done
    echo "  Delete all the jars in $(pwd)/lib and $(pwd)/build, then copy lib and build of the new" >&2
    echo "  version again (and your own plugins, if you have any). See UPGRADING.txt." >&2
    exit 1
fi

# Read the version of a java: sets JAVA_VERSION and JAVA_MAJOR (empty when it cannot be read).
java_version() {
    JAVA_VERSION=$("$1" -version 2>&1 | sed -n 's/^.* version "\([^"]*\)".*$/\1/p' | head -n 1)
    JAVA_MAJOR=${JAVA_VERSION%%.*}
    if [ "$JAVA_MAJOR" = 1 ]; then
        # Old scheme: 1.8.0_x is Java 8
        JAVA_MAJOR=${JAVA_VERSION#1.}
        JAVA_MAJOR=${JAVA_MAJOR%%.*}
    fi
    JAVA_MAJOR=${JAVA_MAJOR%%[!0-9]*}
}

# True if the java is new enough (best effort: if its version cannot be read, it is accepted).
java_is_new_enough() {
    java_version "$1"
    [ -z "$JAVA_MAJOR" ] || [ "$JAVA_MAJOR" -ge "$MIN_JAVA" ]
}

# Select java: JAVA_HOME first, then the PATH. A JAVA_HOME java that is missing or too old
# is skipped with a warning when the java of the PATH can be used (older scripts always
# used the PATH java).
JAVA=
HOME_JAVA=
HOME_WHY=
PATH_WHY=
if [ -n "${JAVA_HOME:-}" ]; then
    HOME_JAVA=$JAVA_HOME/bin/java
    if [ ! -x "$HOME_JAVA" ]; then
        HOME_WHY="has no executable bin/java"
    elif java_is_new_enough "$HOME_JAVA"; then
        JAVA=$HOME_JAVA
    else
        HOME_WHY="is Java $JAVA_VERSION"
    fi
fi
if [ -z "$JAVA" ]; then
    PATH_JAVA=$(command -v java) || PATH_JAVA=
    if [ -z "$PATH_JAVA" ]; then
        PATH_WHY="no java in the PATH"
    elif java_is_new_enough "$PATH_JAVA"; then
        JAVA=$PATH_JAVA
        if [ -n "$HOME_WHY" ]; then
            echo "WARNING: JAVA_HOME ($JAVA_HOME) $HOME_WHY, using $JAVA (Java $JAVA_VERSION) from the PATH instead." >&2
        fi
    else
        PATH_WHY="$PATH_JAVA is Java $JAVA_VERSION"
    fi
fi
if [ -z "$JAVA" ]; then
    echo "ERROR: no usable java found, Java $MIN_JAVA or newer is required." >&2
    [ -n "$HOME_WHY" ] && echo "  JAVA_HOME ($JAVA_HOME) $HOME_WHY" >&2
    echo "  PATH: $PATH_WHY" >&2
    echo "  Install Java $MIN_JAVA or newer, or set JAVA_HOME to it." >&2
    exit 1
fi

# Select the JVM options
if [ -f "slave.jvmoptions" ]; then
    set -- "@slave.jvmoptions"
elif [ -n "${DRFTPD_JVM_OPTS:-}" ]; then
    # shellcheck disable=SC2086
    set -- ${DRFTPD_JVM_OPTS}
else
    # shellcheck disable=SC2086
    set -- ${JVM_OPTS}
fi

# deps.install=true: install MediaInfo when it is missing. In the background, so that the slave does not wait
# for it, and with nothing to ask: see logs/install-deps.log. (Two processes: the JVM gets no child of its own.)
if [ -f install-deps.sh ] && grep -q '^[[:space:]]*deps\.install[[:space:]]*[=:][[:space:]]*true[[:space:]]*$' \
        config/slave.conf 2>/dev/null; then
    mkdir -p logs
    (sh ./install-deps.sh --auto </dev/null >>logs/install-deps.log 2>&1 &)
fi

# exec: the JVM replaces this shell, so signals (systemctl stop, kill) reach it directly.
# shellcheck disable=SC2086
exec "$JAVA" "$@" -classpath "$CLASSPATH" ${OPTIONS} ${PROGRAM}
