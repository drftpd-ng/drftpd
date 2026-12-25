#!/bin/sh
# Checks the messages of the C++ slave against the Java classes of a build ("mvn install" fills runtime/).
# usage: interop.sh INTEROP_PROGRAM RUNTIME_DIR SOURCE_DIR
set -e
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
cp="$2/slave/lib/*:$2/slave/build/*:$2/master/lib/*:$2/master/build/*"

"$1" write "$dir/slave.bin"
java -cp "$cp" "$3/Interop.java" print "$dir/slave.bin" "$dir/slave.txt"
diff "$3/interop.expected" "$dir/slave.txt"

java -cp "$cp" "$3/Interop.java" write "$dir/master.bin" "$dir/names.txt"
"$1" read "$dir/master.bin" "$dir/names.txt"
