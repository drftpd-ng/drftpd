# DrFTPD in C++

This is where DrFTPD 6.0 is written. The plan and the open questions are in
[RFC 0013](../docs/rfc/0013-native-drftpd.md). What works today is a slave, `drftpd-slave`, that connects to the
unchanged Java master of 5.0 in place of a Java slave. It is a development version: try it on a test site.

## Build

A C++20 compiler (GCC or Clang), CMake 3.16, OpenSSL 3 and zlib.

    apt install g++ cmake ninja-build pkg-config libssl-dev zlib1g-dev
    cmake -S native -B build/native -G Ninja
    ninja -C build/native
    ctest --test-dir build/native

Built and tested on Linux x86-64 with GCC and Clang. The code is meant for macOS and ARM too, but nobody has built it
there yet. Windows is not supported.

`-DDRFTPD_SANITIZE=ON` builds with the address and undefined behaviour sanitizers, `-DDRFTPD_TSAN=ON` with the thread
sanitizer. The test `interop` reads every message of the slave with the real Java classes. It runs when there is a
Java 25 on the PATH and `mvn install` has filled `runtime/`.

## Run

Start it in a slave directory of 5.0 in place of `slave.sh`. It reads the same `config/slave.conf` and
`config/diskselection.conf` (or their `.dist` files) and the same `config/drftpd.key`, and writes `logs/slave.log`.

    cd runtime/slave
    /path/to/drftpd-slave

The master asks every slave for the extensions that its plugins need, and refuses a slave that lacks one. This slave
has the ones of all plugins of DrFTPD: zipscript (SFV, zip, MP3 and FLAC), IMDB, MediaInfo, SRR and the speed test
(`speedtest-net`). MediaInfo needs the program `mediainfo`, as with the Java slave. With a plugin from somewhere else
on the master that has a part for the slave, set this in `slave.conf`:

    slave.allow_missing_protocols=true

The slave then goes online, and a request that it does not know fails with an error for that request only.

Extra settings of this slave: `log.debug=true` for more log lines. `SIGHUP` reopens the log file, for logrotate.

## What differs from the Java slave

- Master and slave have different version numbers, so the master logs a warning about that.
- `.conf` files are read as UTF-8, and file names on disk are always UTF-8, whatever the locale is. A name that is not
  valid UTF-8, or that has a backslash, is reported in the log and left out.
- ID3v1 tags of an MP3 are read as UTF-8 or Latin-1. The Java slave gets the fields after an accented letter wrong.
- The speed test does not send `User-Agent: Apache-HttpClient`, and stops at once with
  an upload size that the server refuses. An `https` server is checked with the certificate authorities of the system.
- An MP3 with a damaged header for its length gives 0, not a negative length.
- Slave and master must be from the same line: the messages match those of the 5.0 master.

## Layout

| Files in `src/` | |
| --- | --- |
| `slave`, `main`, `systeminfo` | the connection to the master and its commands |
| `messages`, `javastream` | what is sent, and the Java object format it is sent in |
| `transfer`, `net`, `tls` | file transfers, sockets, TLS |
| `storage`, `diskselection` | the disks |
| `zipscript`, `crc32` | SFV and zip checks |
| `media`, `mediainfo` | MP3, FLAC, NFO and video files |
| `srr`, `srs` | RAR headers and samples for SRR files |
| `speedtest`, `http` | the speed test, and a small HTTP client |
| `util` | log, text, `.conf` files |

`casetable.inc` is written by `tools/GenCaseTable.java`: file names must sort as they do in the Java master.
