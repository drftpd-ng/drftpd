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

# Installs the program outside of DrFTPD that a slave can use: MediaInfo (command line). The slave works
# without it, only the media info of the files on it is missing.
#
# With deps.install=true in config/slave.conf, slave.sh runs it at every start (--auto). Or run it by hand:
#
#   ./install-deps.sh             show the command, ask, then run it
#   ./install-deps.sh --yes       do not ask
#   ./install-deps.sh --dry-run   only show the command
#   ./install-deps.sh --auto      for slave.sh: like --yes, but it never waits for a password, says nothing when
#                                 there is nothing to do, and tries again a day after a failure at the earliest
#
# It uses the package manager of the system and downloads nothing itself. Without deps.install=true DrFTPD
# never runs it: what to install and to trust is the choice of the admin. Most package managers need root
# rights. A slave should not run as root: give its user only this command in sudoers, without a password, e.g.
#   slaveusername ALL=(root) NOPASSWD: /usr/bin/apt-get install -y mediainfo, /usr/bin/apt-get update
#
# Exit codes: 0 MediaInfo works (or --dry-run), 1 it does not, 2 wrong option.

URL=https://mediaarea.net/en/MediaInfo

YES=
DRY_RUN=
AUTO=
SUDO=
for OPTION in "$@"; do
    case $OPTION in
        -y|--yes) YES=1 ;;
        -n|--dry-run) DRY_RUN=1 ;;
        --auto) AUTO=1; YES=1 ;;
        -h|--help)
            echo "Usage: $0 [--yes] [--dry-run] [--auto]"
            echo "Installs MediaInfo (command line) with the package manager of the system."
            exit 0 ;;
        *)
            echo "ERROR: unknown option $OPTION. Usage: $0 [--yes] [--dry-run] [--auto]" >&2
            exit 2 ;;
    esac
done

# Sets VERSION to the first line with a version. False when there is no MediaInfo that works.
mediainfo_works() {
    command -v mediainfo >/dev/null 2>&1 || return 1
    if command -v timeout >/dev/null 2>&1; then
        VERSION=$(timeout 10 mediainfo --version 2>/dev/null) || return 1
    else
        VERSION=$(mediainfo --version 2>/dev/null) || return 1
    fi
    case $VERSION in
        *MediaInfo*) VERSION=$(printf '%s\n' "$VERSION" | sed -n 's/^.*MediaInfoLib - //p') ;;
        *) return 1 ;;
    esac
}

# The slave uses only this program when the setting is there.
DIR=$(dirname "$0")
CONF=$DIR/config/slave.conf
FAILED=$DIR/logs/install-deps.failed
if [ -n "$AUTO" ]; then
    # systemd, launchd and cron start the slave with a short PATH
    PATH=$PATH:/usr/local/bin:/opt/homebrew/bin:/opt/local/bin:/usr/pkg/bin
fi
if [ -f "$CONF" ] && grep -q '^[[:space:]]*mediainfo\.path[[:space:]]*[=:][[:space:]]*[^[:space:]]' "$CONF"; then
    [ -n "$AUTO" ] && exit 0
    echo "NOTE: mediainfo.path is set in $CONF: the slave uses only that program, not an installed package."
fi

if mediainfo_works; then
    [ -n "$AUTO" ] && exit 0
    echo "MediaInfo ${VERSION:-(unknown version)} works already: $(command -v mediainfo). Nothing to do."
    exit 0
fi

if [ -n "$AUTO" ]; then
    # A slave that is restarted again and again must not start the package manager each time.
    [ -f "$FAILED" ] && [ -n "$(find "$FAILED" -mtime -1)" ] && exit 1
    echo "$(date) install-deps.sh --auto (deps.install=true in slave.conf)"
    echo "If it fails it is tried again in a day. To try at the next start, delete logs/install-deps.failed."
    mkdir -p "$DIR/logs"
    : > "$FAILED"
fi

# Select the package manager. With --yes it gets the option that keeps it from asking too.
NOTE=
ROOT=1
if command -v apt-get >/dev/null 2>&1; then
    set -- apt-get install ${YES:+-y} mediainfo
    NOTE="If the package is not found, run 'apt-get update' as root first."
elif command -v dnf >/dev/null 2>&1; then
    set -- dnf install ${YES:+-y} mediainfo
    NOTE="On RHEL, Rocky, Alma and CentOS the package is in EPEL. If it is not found, enable EPEL first: https://docs.fedoraproject.org/en-US/epel/"
elif command -v yum >/dev/null 2>&1; then
    set -- yum install ${YES:+-y} mediainfo
    NOTE="The package is in EPEL. If it is not found, enable EPEL first: https://docs.fedoraproject.org/en-US/epel/"
elif command -v zypper >/dev/null 2>&1; then
    set -- zypper ${YES:+--non-interactive} install mediainfo
elif command -v pacman >/dev/null 2>&1; then
    set -- pacman -S --needed ${YES:+--noconfirm} mediainfo
elif command -v apk >/dev/null 2>&1; then
    set -- apk add mediainfo
    NOTE="The package is in the community repository. If it is not found, enable it in /etc/apk/repositories."
elif command -v brew >/dev/null 2>&1; then
    set -- brew install media-info
    ROOT=
elif command -v port >/dev/null 2>&1 && [ "$(uname -s)" = Darwin ]; then
    set -- port ${YES:+-N} install mediainfo
elif command -v pkg >/dev/null 2>&1 && [ "$(uname -s)" = FreeBSD ]; then
    set -- pkg install ${YES:+-y} mediainfo
else
    echo "ERROR: no known package manager found (apt-get, dnf, yum, zypper, pacman, apk, brew, port on macOS, pkg on FreeBSD)." >&2
    echo "  Install the command line version of MediaInfo yourself: $URL" >&2
    echo "  If the slave does not find it, set mediainfo.path in config/slave.conf." >&2
    exit 1
fi

USER_ID=$(id -u)
if [ -n "$ROOT" ] && [ "$USER_ID" != 0 ]; then
    if ! command -v sudo >/dev/null 2>&1; then
        echo "This needs root rights, and there is no sudo here. Run this as root:"
        echo "  $*"
        [ -n "$NOTE" ] && echo "$NOTE"
        [ -n "$DRY_RUN" ] && exit 0
        exit 1
    fi
    if [ -n "$AUTO" ]; then
        SUDO="sudo -n"
        echo "This needs root rights: the command uses sudo, which must not need a password (see install-deps.sh)."
    else
        SUDO=sudo
        echo "This needs root rights: the command uses sudo, which can ask for your password."
    fi
    # shellcheck disable=SC2086
    set -- $SUDO "$@"
elif [ -z "$ROOT" ] && [ "$USER_ID" = 0 ]; then
    echo "Homebrew does not run as root. Run this as the user Homebrew belongs to:"
    echo "  $*"
    [ -n "$DRY_RUN" ] && exit 0
    exit 1
fi

echo "MediaInfo is missing or does not work. Command to install it:"
echo "  $*"
[ -n "$NOTE" ] && echo "$NOTE"
[ -n "$DRY_RUN" ] && exit 0

if [ -z "$YES" ]; then
    printf 'Run it now? [y/N] '
    read -r ANSWER || ANSWER=
    case $ANSWER in
        y|Y|yes|YES|Yes) ;;
        *)
            echo "Nothing was installed."
            exit 1 ;;
    esac
fi

# The package lists of a new machine are empty or old: get them, then try once more.
install_package() {
    "$@" && return 0
    [ -n "$YES" ] || return 1
    case "$*" in
        *apt-get\ install*) ;;
        *) return 1 ;;
    esac
    echo "Trying again after apt-get update."
    # shellcheck disable=SC2086
    ${SUDO:-} apt-get update && "$@"
}

if ! install_package "$@"; then
    echo "ERROR: the command failed, see above. Other ways to install MediaInfo: $URL" >&2
    exit 1
fi
hash -r
if mediainfo_works; then
    [ -n "$AUTO" ] && rm -f "$FAILED"
    echo "MediaInfo ${VERSION:-(unknown version)} works: $(command -v mediainfo). A running slave finds it within a minute."
    exit 0
fi
echo "ERROR: the command ended without an error, but mediainfo does not work." >&2
echo "  Try it: mediainfo --version. If it is not in the PATH, set mediainfo.path in config/slave.conf." >&2
exit 1
