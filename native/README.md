# DrFTPD in C++

This is where DrFTPD 6.0 is written. The plan and the open questions are in
[RFC 0013](../docs/rfc/0013-native-drftpd.md). There are two programs:

- `drftpd-slave` connects to the unchanged Java master of 5.0, or to the C++ master, in place of a Java slave.
- `drftpd-master` has the core of the master: users and groups, permissions, the file system, slaves, FTP with TLS,
  and the `SITE` commands of the core. It works on the data of a 5.0 site, with slaves in C++ or Java. It has the
  bundled plugins named below, with the IRC bot.

Both are development versions: try them on a test site, the master on a copy of the site.
[Trying DrFTPD 6.0 on a copy of your site](../docs/trying-6.0.md) has the steps.

## Build

A C++20 compiler (GCC or Clang), CMake 3.16, OpenSSL 3 and zlib.

    apt install g++ cmake ninja-build pkg-config libssl-dev zlib1g-dev
    cmake -S native -B build/native -G Ninja
    ninja -C build/native
    ctest --test-dir build/native

Built and tested on Linux x86-64 with GCC and Clang. The build for Linux on 64-bit ARM passes the tests in an emulator.
The code also compiles for macOS on Apple silicon, but has not run there yet. Windows is not supported.

`-DDRFTPD_SANITIZE=ON` builds with the address and undefined behaviour sanitizers, `-DDRFTPD_TSAN=ON` with the thread
sanitizer. The test `site` starts a master and a slave with the plugins and uses them through FTP and IRC. The test
`interop` reads every message of the slave and of the master with the real Java classes. It runs when there is a
Java 25 on the PATH and `mvn install` has filled `runtime/`.

## Run the slave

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

## Run the master

Start it in a copy of a master directory of 5.0 (one of 4.0.16 works, too). It reads the same `config/` (or the `.dist` files), the same
`userdata/` and the same `config/drftpd.key`, and writes `logs/master.log`.

    cd runtime/master
    /path/to/drftpd-master

At the first start it copies `userdata/`, without the search index, to `userdata/backup-before-6.0-<time>` and leaves a
note in `userdata/backup-6.0.txt`. It does not start when that fails. Delete the copy when you no longer need it, but
keep the note: without it the next start makes another copy.

It writes the users, groups, slaves and files in the format of 5.0, so the Java master can read them again. Before going
back to Java, remove the files that you added to `config/commands/` for C++ plugins; afterwards run
`SITE REBUILDINDEX`, because the C++ master leaves the search index alone.

`SITE DOCTOR` checks the commands, addresses, certificates and slaves. `SITE REBUILDINDEX` and `REFRESHINDEX` have
nothing to do here, because there is no index.

The commands come from `config/commands/ftp/*.conf`, as before. At the start the master names the ones it does not
have yet in one warning, and answers them with `502`. `SITE RELOAD` reads the configuration again. `SIGTERM` and
`SITE SHUTDOWN` write everything to disk and end it.

## Bundled plugins

They are part of `drftpd-master`, and use the configuration, themes and data of 5.0. One is on when its file in
`config/plugins` (or its `.dist`) exists, unless `disabled=` in `config/plugins.conf` names it.

- **zipscript**: checks uploads against the `.sfv`, zip files and the audio rules; status bar, missing files, race
  results, MP3, FLAC and DIZ information, the `.m3u` and race files, `SITE RESCAN`, and the messages about races.
- **statistics**: `SITE ALUP`, `GALUP`, `STATS`, `TRAFFIC` and the like, and the credit limits. Part of the master, always on.
- **jobs**: copies files from slave to slave (`SITE ADDJOB`, `LISTJOBS` and so on). After one file the next one starts
  at once; `sleepSeconds` in `jobs.conf` is the time between two looks for work, and after an error. A job follows its
  file when that is moved.
- **mirror**: makes such jobs for uploads, by `mirror.conf`, and deletes the copies some time after `SITE PRE`.
- **autonuke**: nukes incomplete and empty releases, and those without a file that they need. `interval`
  in `autonuke.conf` is the time between two checks in seconds (default 60).
- **nukefilter**: nukes new directories by their names. A list of years only counts for names with a year, and
  the directory of a section itself is never nuked.
- **dupecheck**: refuses names that are already on the site, and `SITE UNDUPE`.
- **trial**: `SITE TOP`, `CUT` and `PASSED`, and what happens to users at the end of a day, week or month. The listings
  show the last place that stays as passing, as the end of the period does.
- **traffic**: minimum and maximum speeds, kicks and bans. The rules look at the directory of the file.
- **links**: makes and deletes links to incomplete releases, to those without `.nfo`, `.sfv` or sample, to the latest
  ones, and to all by genre, year or artist; `SITE FIXLINKS`. They are made in the background, a moment after what
  changed. `sortby=language` needs mediainfo.
- **request**: `SITE REQUEST`, `REQUESTS`, `REQFILLED`, `REQDEL` and `FIXREQUESTS`, with the limit per week.
- **autofreespace**: deletes the oldest releases. `cycleTime` can also have a unit, such as `30s`.
- **archive**: moves or copies releases to other slaves or directories by the rules of `archive.conf`; `SITE ARCHIVE`,
  `LISTARCHIVETYPES` and `LISTARCHIVEQUEUE`. `cycletime` can have a unit, too. A rule that can not work, such as one
  with too few slaves, is left out with an error in the log, and the others stay on.
- **rulescheck**: checks the names of new releases against rules; `SITE RULESET` and `RULESCHECK`. There is no time
  limit for a regular expression to set (`limits.regex.millis`), it stops by itself after too many steps.
- **srr**: writes SRR files with the samples; `SITE SRR`. The file for a release does not only come after its last RAR
  volume, but also after an `.sfv` that was uploaded last.
- **mediainfo**: asks the slaves for what the program `mediainfo` tells about new videos, deletes those that are not
  valid (the uploader is told), shows media bars, and nukes releases with audio in other languages. A `/` in a value of
  the bar, as in `kb/s`, is a `-` there: a name can not have it.
- **find**: `SITE FIND`, `SEARCH` and `DUPE`. There is no index to build or to repair: they look at the files that the
  master has in memory. An option with a value that makes no sense, such as a date with a month 13 or a slave that does
  not exist, is an error, and `-deletefromslaves` keeps the last copy of a file. It has no
  `.conf` in `config/plugins`, and is on unless `disabled=` names it.
- **imdb**: `SITE IMDB`, `CREATEIMDB`, `REMOVEIMDB` and `IMDBQUEUE`, the bar and the `-imdb...` options of `SITE FIND`.
  Movies come from the link in the `.nfo` or a search for the name of the release, with the same sources and settings.
  `-imdbrating 7.5:` and `-imdbrating 75:` are the same.
- **speedtest**: deletes what is uploaded to the directories for speed tests.
- **speedtest.net**: `SITE SPEEDTEST` and `REFRESHSPEEDTEST`. `url.servers` is the address of the list of servers, if it
  is not the one of speedtest.net.
- **tvmaze**: `SITE TV`, `CREATETV`, `REMOVETV` and `TVQUEUE`, the bar and the `-tv...` options of `SITE FIND`. `url.api`
  is the address to ask, `https://api.tvmaze.com` if there is none.
- **sitebot**: the IRC bot, or several, with `irc.conf`, `irc.announce.conf`, `config/commands/irc` and the themes of
  5.0: TLS, SASL, Blowfish with DH1080, `SITE IRC` and the `!` commands. It is on with `activated=true` in `irc.conf`.
- **sysop**, **dailystats**, **raceleader**, **prebw**: more messages for IRC, only with the sitebot: account commands
  and logins, the best of the day, week and month, who leads a race, and the speeds after `SITE PRE`. The percentage of
  raceleader is the part of the release that the leader has uploaded.

## Plugins

A plugin is a shared library that uses only the header [`drftpd/plugin.h`](include/drftpd/plugin.h) and the C++
standard library. It can add commands, run before and after other commands, listen to events such as an upload, do work
at regular times, add entries to listings, read and change files and users, and keep data of its own with a file or a
user. [`plugins/example.cpp`](plugins/example.cpp) shows most of that in about 100 lines.

    c++ -std=c++20 -O2 -fPIC -shared -I/path/to/drftpd/native/include -o plugins/example.so example.cpp

`config/plugins.conf` in the master directory names the plugins to load, see [`plugins.conf.dist`](config/plugins.conf.dist).
A plugin that was built for another version of the interface, or with another C++ standard library, is refused, and the
master does not start. A plugin runs inside the master, so load only plugins that you trust.

The interface can still change until 6.0 is released.

## What differs from the Java slave

- Master and slave have different version numbers, so the master logs a warning about that.
- `.conf` files are read as UTF-8, and file names on disk are always UTF-8, whatever the locale is. A name that is not
  valid UTF-8, or that has a backslash, is reported in the log and left out.
- ID3v1 tags of an MP3 are read as UTF-8 or Latin-1. The Java slave gets the fields after an accented letter wrong.
- The speed test stops at once with an upload size that the server refuses. An `https` server is checked with the
  certificate authorities of the system.
- An MP3 with a damaged header for its length gives 0, not a negative length.
- The master must be 5.0 or 6.0: the messages match those of 5.0.

## What differs from the Java master

- File names in listings are sent as the client sent them, as in all replies. The Java master sends UTF-8 in
  listings and Latin-1 in replies.
- Texts are read as UTF-8, whatever the locale is.
- `SITE HELP` also finds the commands of `SITE` when `SITE` is part of the search.
- After an upload, zipscript shows the tags of that MP3 or FLAC file, not those of the first one of the release.
- After a resumed upload, zipscript checks the whole file.
- `SITE STATUS` has no `vm`, `classes`, `gc` and `cm`, which are about Java.
- `SITE NUKE` shows the release without the path of its section, and `SITE UNNUKE` its new name.
- An invalid line in `securepass.conf` or `ipsecurity.conf` stops the start, it is not skipped.
- `SITE RESCAN` leaves out files that are still being uploaded, also checks directories that have only zip files, and
  stops with `ABOR`.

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
| `requests` | what the master sends to a slave |

| Files in `src/master/` | |
| --- | --- |
| `main`, `master` | start, settings, events, end |
| `connections`, `session`, `commands` | FTP connections, and how a command is found and run |
| `logincommands`, `filecommands`, `listcommands`, `transfercommands` | the FTP commands |
| `sitecommands`, `slavecommands`, `usercommands` | the `SITE` commands |
| `vfs`, `files`, `metadata`, `json` | the file system and what is stored of it |
| `accounts`, `passwords`, `permissions`, `pattern` | users, groups, `perms.conf` |
| `slaves`, `selection` | the slaves, and which one gets a transfer |
| `accountrules` | the rules for passwords and masks, expiry dates and notes of users |
| `nukes` | `SITE NUKE` and what belongs to it, `SITE APPROVE` |
| `sections` | `sections.conf` and the directories of dated sections |
| `plugins` | loads plugins and does what they ask for |
| `backup` | copies the data before the first start |
| `doctor` | `SITE DOCTOR` |
| `text` | themes, sizes, times |

| Files in `src/plugins/` | |
| --- | --- |
| `bundled` | which of these plugins are on |
| `releases` | what `.sfv`, zip and audio files tell about a release |
| `ruleset`, `rulescheck` | rules for the names of releases |
| `srrbuilder`, `srrfile` | SRR files |
| `mediabar`, `languages` | mediainfo |
| `find`, `findoptions`, `finddupes` | `SITE FIND` |
| `imdb`, `moviesearch` | IMDB: the plugin, and searching movies on the web |
| `tvmaze`, `tvshow` | TvMaze: the plugin, and what is known about a show |
| `speedtests` | both plugins for speed tests |
| `sitebot/` | the IRC bot: `sitebot` (all bots, commands, `SITE IRC`), `bot`, `connection`, `sasl`, `fish` (Blowfish), `announceconfig` (which message goes where), `botconfig`, `limits`, `irctext` |
| `raceannouncer` | the messages about races |
| `sysop`, `dailystats`, `raceleader`, `prebw` | the other messages for IRC |
| `lookup`, `plaintext` | what they use: a queue, a cache, HTTP; text of web pages |
| `archive`, `autofreespace`, `autonuke`, `dupecheck`, `links`, `nukefilter`, `requests`, `traffic`, `trial` | the plugins of these names |
| `zipscript`, `zipscriptsettings`, `audiorules`, `rescan` | zipscript |

`casetable.inc` is written by `tools/GenCaseTable.java`: file names must sort as they do in the Java master.
