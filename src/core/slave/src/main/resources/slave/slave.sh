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
# The java used is $JAVA_HOME/bin/java when JAVA_HOME points to a java executable, else
# the first java found in the PATH.

# Minimum Java major version, keep in sync with maven.compiler.release in the root pom.xml.
MIN_JAVA=17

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

# Select java
JAVA=
if [ -n "${JAVA_HOME:-}" ]; then
    if [ -x "$JAVA_HOME/bin/java" ]; then
        JAVA=$JAVA_HOME/bin/java
    else
        echo "WARNING: JAVA_HOME ($JAVA_HOME) has no executable bin/java, using java from the PATH." >&2
    fi
fi
if [ -z "$JAVA" ]; then
    JAVA=$(command -v java) || JAVA=
fi
if [ -z "$JAVA" ]; then
    echo "ERROR: java not found. Install Java $MIN_JAVA or newer, or set JAVA_HOME." >&2
    exit 1
fi

# Check the java version (best effort: if it cannot be read, carry on)
JAVA_VERSION=$("$JAVA" -version 2>&1 | sed -n 's/^.* version "\([^"]*\)".*$/\1/p' | head -n 1)
JAVA_MAJOR=${JAVA_VERSION%%.*}
if [ "$JAVA_MAJOR" = 1 ]; then
    # Old scheme: 1.8.0_x is Java 8
    JAVA_MAJOR=${JAVA_VERSION#1.}
    JAVA_MAJOR=${JAVA_MAJOR%%.*}
fi
JAVA_MAJOR=${JAVA_MAJOR%%[!0-9]*}
if [ -n "$JAVA_MAJOR" ] && [ "$JAVA_MAJOR" -lt "$MIN_JAVA" ]; then
    echo "ERROR: Java $MIN_JAVA or newer is required, but $JAVA is version $JAVA_VERSION." >&2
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

# exec: the JVM replaces this shell, so signals (systemctl stop, kill) reach it directly.
# shellcheck disable=SC2086
exec "$JAVA" "$@" -classpath "$CLASSPATH" ${OPTIONS} ${PROGRAM}
