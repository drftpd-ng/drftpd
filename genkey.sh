#!/bin/sh
# Creates the keystore (drftpd.key) used for TLS in the current directory.
# The keystore password is random unless -p is given, and is never written to a file:
# it is printed once at the end together with the lines to put in the config files.

usage() {
    cat <<USAGE
Usage: $0 [-p password] [-n hostname] [-d days] [-f]
  -p password   use this keystore password instead of a random one
                (-p drftpd gives the old behaviour: password "drftpd")
  -n hostname   add DNS:hostname as Subject Alternative Name
  -d days       validity in days (default 365)
  -f            overwrite an existing drftpd.key
Anything after the options is passed on to keytool.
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
    ''|*[!0-9]*) echo "Error: -d expects a number of days" >&2; exit 2 ;;
esac

if ! command -v keytool >/dev/null 2>&1; then
    echo "Error: keytool not found, install a JDK and make sure it is on the PATH" >&2
    exit 1
fi

if [ -e drftpd.key ] && [ "$FORCE" -ne 1 ]; then
    echo "Error: drftpd.key already exists in $(pwd), refusing to overwrite it (use -f to replace it)" >&2
    exit 1
fi

if [ -z "$PASSWORD" ]; then
    # 24 characters from [A-Za-z0-9], taken from the system random generator
    PASSWORD=$(head -c 256 /dev/urandom | od -An -v -tx1 | tr -d ' \n' | head -c 64 | xxd -r -p 2>/dev/null)
    PASSWORD=$(head -c 64 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24)
    if [ "${#PASSWORD}" -lt 24 ]; then
        echo "Error: could not generate a random password, use -p <password>" >&2
        exit 1
    fi
    RANDOM_PW=1
else
    RANDOM_PW=0
    if [ "${#PASSWORD}" -lt 6 ]; then
        echo "Error: the keystore password must have at least 6 characters" >&2
        exit 2
    fi
fi

[ "$FORCE" -eq 1 ] && rm -f drftpd.key

# The password is handed to keytool through the environment, not on the command line, so it
# does not show up in the process list.
DRFTPD_KEYPASS=$PASSWORD
export DRFTPD_KEYPASS

if [ -n "$HOSTNAME_SAN" ]; then
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd \
        -dname CN=drftpd -ext "SAN=dns:$HOSTNAME_SAN" -keypass:env DRFTPD_KEYPASS \
        -keystore "drftpd.key" -storetype pkcs12 -storepass:env DRFTPD_KEYPASS -validity "$DAYS" "$@"
else
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd \
        -dname CN=drftpd -keypass:env DRFTPD_KEYPASS \
        -keystore "drftpd.key" -storetype pkcs12 -storepass:env DRFTPD_KEYPASS -validity "$DAYS" "$@"
fi
STATUS=$?
if [ "$STATUS" -ne 0 ]; then
    echo "Error: keytool failed (exit code $STATUS), drftpd.key was not created" >&2
    exit "$STATUS"
fi

echo
echo "Created $(pwd)/drftpd.key (copy it to the config folder of the master and the slaves)."
if [ "$RANDOM_PW" -eq 1 ]; then
    echo "The password was generated at random and is NOT stored anywhere else. Note it down now."
fi
echo
echo "Add these lines to config/master.conf:"
echo "ssl.keystore.password=$PASSWORD"
echo "slavemanager.ssl.keystore.password=$PASSWORD"
echo
echo "Add these lines to config/slave.conf:"
echo "ssl.keystore.password=$PASSWORD"
echo "master.ssl.keystore.password=$PASSWORD"
