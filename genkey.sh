#!/bin/sh
# Creates the keystore (drftpd.key) used for TLS in the current directory.
# The keystore password is random unless -p is given, and is never written to a file:
# it is printed once at the end together with the config lines to use.

usage() {
    cat <<USAGE
Usage: $0 [-p password] [-n hostname] [-d days] [-f] [-- keytool options]
  -p password   use this keystore password instead of a random one
                (-p drftpd gives the old behaviour: password "drftpd").
                It must not contain a backslash.
  -n hostname   add DNS:hostname as Subject Alternative Name
  -d days       validity in days (default 365)
  -f            replace an existing drftpd.key (the old one is kept if keytool fails)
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
trap 'rm -f "$TMPKEY"' EXIT HUP INT TERM

# The password is handed to keytool through the environment, not on the command line, so it
# does not show up in the process list.
DRFTPD_KEYPASS=$PASSWORD
export DRFTPD_KEYPASS

if [ -n "$HOSTNAME_SAN" ]; then
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd \
        -dname CN=drftpd -ext "SAN=dns:$HOSTNAME_SAN" -keypass:env DRFTPD_KEYPASS \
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
if ! mv -f "$TMPKEY" drftpd.key; then
    printf '%s\n' "Error: could not write drftpd.key" >&2
    exit 1
fi

echo
printf '%s\n' "Created $(pwd)/drftpd.key (copy it to the config folder of the master and the slaves)."
if [ "$RANDOM_PW" -eq 1 ]; then
    printf '%s\n' "The password was generated at random and is NOT stored anywhere else. Note it down now."
fi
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
printf '%s\n' "Running this on a slave to give it its own key (needed to pin slave certificates)?"
printf '%s\n' "Then only the slave.conf lines apply on that slave; the master keeps its own key."
