#!/bin/sh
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

# Creates the keystore (drftpd.key) used for TLS in the current directory, and exports its
# public certificate to drftpd.pem. drftpd.key is private: keep it on this machine only.
# The keystore password is random unless -p is given, and is never written to a file:
# it is printed once at the end together with the config lines to use.

usage() {
    cat <<USAGE
Usage: $0 [-p password] [-n hostname] [-d days] [-f] [-- keytool options]
  -p password   use this keystore password instead of a random one
                (-p drftpd gives the old behaviour: password "drftpd").
                It must not contain a backslash.
  -n hostname   add DNS:hostname as Subject Alternative Name (IP:address when an
                IP address is given)
  -d days       validity in days (default 365)
  -f            replace an existing drftpd.key (the old one is kept if keytool fails)
                drftpd.pem is always rewritten from drftpd.key
Everything after -- is passed on to keytool, for example the old way of setting
the validity: $0 -- -validity 730
USAGE
}

PASSWORD=""
HOSTNAME_SAN=""
DAYS=365
FORCE=0

while getopts "p:n:d:fh" opt; do
    case "$opt" in
        p) PASSWORD=$OPTARG ;;
        n) HOSTNAME_SAN=$OPTARG ;;
        d) DAYS=$OPTARG ;;
        f) FORCE=1 ;;
        h) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
done

shift $((OPTIND - 1))

case "$DAYS" in
    ''|*[!0-9]*) printf '%s\n' "Error: -d expects a number of days" >&2; exit 2 ;;
esac

if ! command -v keytool >/dev/null 2>&1; then
    printf '%s\n' "Error: keytool not found, install a JDK and make sure it is on the PATH" >&2
    exit 1
fi

if [ -e drftpd.key ] && [ "$FORCE" -ne 1 ]; then
    printf '%s\n' "Error: drftpd.key already exists in $(pwd), refusing to overwrite it (use -f to replace it)" >&2
    exit 1
fi

if [ -z "$PASSWORD" ]; then
    # 24 characters from [A-Za-z0-9], taken from the system random generator
    PASSWORD=$(head -c 96 /dev/urandom | base64 2>/dev/null | tr -dc 'A-Za-z0-9' | head -c 24)
    if [ "${#PASSWORD}" -lt 24 ]; then
        # no base64 available: use hex digits instead
        PASSWORD=$(head -c 32 /dev/urandom | od -An -v -tx1 | tr -d ' \n' | head -c 32)
    fi
    if [ "${#PASSWORD}" -lt 24 ]; then
        printf '%s\n' "Error: could not generate a random password, use -p <password>" >&2
        exit 1
    fi
    RANDOM_PW=1
else
    RANDOM_PW=0
    case "$PASSWORD" in
        *[\\]*) printf '%s\n' "Error: the password must not contain a backslash" >&2; exit 2 ;;
    esac
    if [ "${#PASSWORD}" -lt 6 ]; then
        printf '%s\n' "Error: the keystore password must have at least 6 characters" >&2
        exit 2
    fi
fi

# The new key is created next to the old one and only moved over it when keytool succeeded,
# so a failure with -f leaves the existing drftpd.key alone.
TMPKEY="drftpd.key.new.$$"
rm -f "$TMPKEY"
# drftpd.key holds the private key: create it readable by its owner only (umask 077 while keytool
# writes it, chmod 600 once it is in place). The umask is restored before drftpd.pem is written: the
# certificate is public and keeps the usual permissions.
OLD_UMASK=$(umask)
umask 077
TMPPEM="drftpd.pem.new.$$"
rm -f "$TMPPEM"
trap 'rm -f "$TMPKEY" "$TMPPEM"' EXIT HUP INT TERM

# The password is handed to keytool through the environment, not on the command line, so it
# does not show up in the process list.
DRFTPD_KEYPASS=$PASSWORD
export DRFTPD_KEYPASS

# An IP address must be an IP entry of the certificate: a DNS entry never matches an address
case "$HOSTNAME_SAN" in
    *:*) SAN_TYPE=ip ;;
    *[!0-9.]*) SAN_TYPE=dns ;;
    *.*.*.*) SAN_TYPE=ip ;;
    *) SAN_TYPE=dns ;;
esac

if [ -n "$HOSTNAME_SAN" ]; then
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd \
        -dname CN=drftpd -ext "SAN=$SAN_TYPE:$HOSTNAME_SAN" -keypass:env DRFTPD_KEYPASS \
        -keystore "$TMPKEY" -storetype pkcs12 -storepass:env DRFTPD_KEYPASS -validity "$DAYS" "$@"
else
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd \
        -dname CN=drftpd -keypass:env DRFTPD_KEYPASS \
        -keystore "$TMPKEY" -storetype pkcs12 -storepass:env DRFTPD_KEYPASS -validity "$DAYS" "$@"
fi
STATUS=$?
if [ "$STATUS" -ne 0 ] || [ ! -f "$TMPKEY" ]; then
    printf '%s\n' "Error: keytool failed (exit code $STATUS), drftpd.key was not created or changed" >&2
    [ "$STATUS" -eq 0 ] && STATUS=1
    exit "$STATUS"
fi
umask "$OLD_UMASK"
# Export the public certificate (drftpd.pem) so it can be given to other machines or pinned.
# It is exported from the new key before that key replaces drftpd.key, so a failure here leaves both
# files as they were and no password is lost. drftpd.pem is always rewritten from the new key.
if ! EXPORT_OUT=$(keytool -exportcert -rfc -alias drftpd -keystore "$TMPKEY" -storepass:env DRFTPD_KEYPASS \
        -file "$TMPPEM" 2>&1) || [ ! -s "$TMPPEM" ]; then
    printf '%s\n' "$EXPORT_OUT" >&2
    printf '%s\n' "Error: the certificate could not be exported, drftpd.key and drftpd.pem were not created or changed" >&2
    exit 1
fi
if ! mv -f "$TMPKEY" drftpd.key; then
    printf '%s\n' "Error: could not write drftpd.key" >&2
    exit 1
fi
if ! chmod 600 drftpd.key; then
    printf '%s\n' "Warning: could not restrict drftpd.key to its owner, run: chmod 600 $(pwd)/drftpd.key" >&2
fi
if ! mv -f "$TMPPEM" drftpd.pem; then
    printf '%s\n' "Warning: drftpd.key was written but drftpd.pem could not be (export it with: keytool -exportcert -rfc -alias drftpd -keystore drftpd.key -file drftpd.pem)" >&2
fi
FINGERPRINT=$(keytool -J-Duser.language=en -J-Duser.country=US -printcert -file drftpd.pem 2>/dev/null | sed -n 's/^[[:space:]]*SHA256:[[:space:]]*//p' | head -n 1)

echo
printf '%s\n' "Created $(pwd)/drftpd.key (PRIVATE: keep it on this machine only, never copy it to another machine)."
printf '%s\n' "Created $(pwd)/drftpd.pem (the public certificate, safe to copy)."
printf '%s\n' "SHA-256 fingerprint: ${FINGERPRINT:-unknown (run: keytool -printcert -file drftpd.pem)}"
if [ "$RANDOM_PW" -eq 1 ]; then
    printf '%s\n' "The password was generated at random and is NOT stored anywhere else. Note it down now."
fi
echo
printf '%s\n' "Every machine (master and each slave) should have its own drftpd.key, made by running this script on it."
echo
printf '%s\n' "On the MASTER: copy drftpd.pem to each slave as config/master.pem, and in each slave's config/slave.conf set:"
printf '%s\n' "master.ssl.verification_mode=certificate"
printf '%s\n' "master.ssl.certificate_authorities.1=config/master.pem"
echo
printf '%s\n' "On a SLAVE (run this script on the slave itself): pin its certificate on the master with:"
printf '%s\n' "SITE SLAVE <slavename> SET fingerprint SHA256:${FINGERPRINT:-<fingerprint>}"
echo
printf '%s\n' "In config/master.conf ADD:"
printf '%s\n' "ssl.keystore.password=$PASSWORD"
printf '%s\n' "and SET (replace the existing value of):"
printf '%s\n' "slavemanager.ssl.keystore.password=$PASSWORD"
echo
printf '%s\n' "In config/slave.conf ADD:"
printf '%s\n' "ssl.keystore.password=$PASSWORD"
printf '%s\n' "and SET (replace the existing value of):"
printf '%s\n' "master.ssl.keystore.password=$PASSWORD"
echo
printf '%s\n' "(Use the master.conf lines on the master and the slave.conf lines on a slave, each with its own password.)"
