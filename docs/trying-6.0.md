# Trying DrFTPD 6.0 on a copy of your site

DrFTPD 6.0 is being rewritten in C++ on the branch `6.0`. It is not released: this guide is for site owners who want to
try it and tell us what goes wrong. You run a second master, with a copy of your configuration and data, next to your
real site. The real site stays as it is.

It takes a Linux machine, about 2 GB of disk space for the build, and room for a copy of `config/` and `userdata/`.
The programs are described in [native/README.md](../native/README.md).

## What has been tested

| | |
| --- | --- |
| Linux on x86-64 (Ubuntu 24.04, GCC and Clang) | built and tested, with automatic tests and by hand |
| Linux on 64-bit ARM | built (Ubuntu 24.04, GCC), and the automatic tests pass in an emulator; not tried on a real machine |
| macOS on Apple silicon | the programs compile for it, but nobody has built or run them on a Mac yet |
| Windows | not supported |
| Data of a 5.0 site | tested, with small sites that were made for the tests |
| Data of a 4.0.16 site | tested once, with a small site: users, groups, files, nukes, requests and race results came over |
| Data of older versions | not tested |
| IRC bot | tested with a small IRC server made for the tests, not on a real network |
| A real site with real users | **not yet. That is what this guide is for** |

## Four rules

1. **Work on a copy.** Never start 6.0 in the directory of your real master.
2. **Never give a test slave the disks of a real slave.** The test master may delete or move files there: by a command,
   or by a plugin such as autonuke, archive or autofreespace.
3. **Do not let your real slaves connect to the test master.** They do not, as long as you leave their `slave.conf`
   alone and the test master has its own address or its own port for slaves.
4. **Do not copy the data of the test master back to the real site.** It has the changes of the test in it, such as
   deleted files.

The copy has the passwords of your users (as hashes), and what is in `irc.conf`. Keep it as safe as the real one:
`chmod 700` the directory. Your users could also log in to the test master, see step 3.

## 1. Build 6.0

On Debian or Ubuntu:

    sudo apt install git g++ cmake ninja-build pkg-config libssl-dev zlib1g-dev
    git clone --branch 6.0 https://github.com/drftpd-ng/drftpd.git ~/drftpd-6.0
    cd ~/drftpd-6.0
    cmake -S native -B build/native -G Ninja
    ninja -C build/native
    ctest --test-dir build/native --output-on-failure

It needs GCC or Clang with C++20, CMake 3.16 and OpenSSL 3. The tests take about two minutes. Java is not needed: the
test `interop` is skipped without it.

On a Mac, with [Homebrew](https://brew.sh):

    xcode-select --install
    brew install cmake ninja openssl@3
    git clone --branch 6.0 https://github.com/drftpd-ng/drftpd.git ~/drftpd-6.0
    cd ~/drftpd-6.0
    cmake -S native -B build/native -G Ninja -DOPENSSL_ROOT_DIR="$(brew --prefix openssl@3)"
    ninja -C build/native

If that fails, the first error is worth a report (step 8), and a Linux machine or a virtual machine with Linux is the
way to go on.

## 2. Copy the master

Stop the real master with `SITE SHUTDOWN` before you copy, and start it again after that. A copy of a running master
can miss the last changes.

    mkdir -p -m 700 ~/try/master
    cd /path/to/your/master
    tar cf - --exclude 'userdata/index*' config userdata | tar xpf - -C ~/try/master

This leaves out the search index, which can be large and is not needed. When the test runs on another machine, copy
`~/try/master` to it.

Then add the `.dist` files and default themes of 6.0. Your own `.conf` files and themes stay as they are:

    cd ~/drftpd-6.0
    for d in $(find src -path '*/src/main/resources/master/config' -type d); do cp -R "$d/." ~/try/master/config/; done

If you have a `config/commands/ftp/core.conf` of your own, it replaces `core.conf.dist`, as always, and lacks the commands
that are newer than it. Copy at least the block `SITE DOCTOR { ... }` from `core.conf.dist` to it, because step 4 uses
that. Coming from 4.x, also read "Upgrading to 5.0" in [UPGRADING.txt](../UPGRADING.txt).

## 3. Change the copy, so that it can not get in the way

In `~/try/master/config/master.conf` (copy `master.conf.dist` if you have none):

- `master.port` and `master.bindport`: other ports than those of the real master, if it runs on the same machine. This
  guide uses `master.port=2141` and `master.bindport=1141`.
- `master.ip=127.0.0.1` when only you, on this machine, should reach it. Otherwise your users can log in, too. An
  address of the real machine that this one does not have stops the start.
- `master.slave.ip` and `master.data.ip`, if you have set them: comment them out, and `pasv_addr` in `perms.conf`, too.

In `~/try/master/config/plugins/irc.conf`, if you have one: `activated=false` for now. Step 7 turns it on.

Some plugins delete or move files on their own. That can only touch the test slave and the copy, but it can confuse a
first test. To leave them off, create `~/try/master/config/plugins.conf` with this line, with spaces between
the names:

    disabled=autofreespace autonuke archive mirror

Take them out of the line again when you want to test them.

## 4. Start the master

    cd ~/try/master
    ~/drftpd-6.0/build/native/drftpd-master

It stays in the foreground, and Ctrl+C ends it. Everything that it says is also in `logs/master.log`. At the first start
it copies the data to `userdata/backup-before-6.0-<time>`. To start the test again from
the beginning, stop it, delete `~/try/master` and repeat steps 2 and 3.

Look for these lines:

- `Listening for FTP clients`: it runs.
- `ERROR` and `WARN`: read all of them. It is normal that it names the commands of plugins that are off, such as
  `SITE IRC`.
- `is not a PKCS12 file`: your `drftpd.key` is of an old type. The message tells how to convert it.

Log in with your usual account, on the new port. Then try:

    SITE DOCTOR
    SITE SLAVES
    SITE USERS

`SITE DOCTOR` checks the commands, addresses, certificates and slaves. Two of its findings are normal here: a `WARN` for
each command of a plugin that is off, and a `FAIL` for each of your real slaves, because they are offline. Their files
are still in the listings, marked as offline.

## 5. Add a test slave

The test slave gets a name of its own, here `try`, and an empty directory for its files:

    mkdir -p ~/try/slave/site
    cp -R ~/drftpd-6.0/src/core/slave/src/main/resources/slave/config ~/try/slave/
    cd ~/try/slave
    cp config/slave.conf.dist config/slave.conf

In `config/slave.conf`:

    slave.name=try
    master.host=127.0.0.1
    master.bindport=1141

Give it a certificate:

    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:secp384r1 -nodes -days 365 -subj /CN=drftpd \
        -keyout key.pem -out certificate.pem
    openssl pkcs12 -export -name drftpd -inkey key.pem -in certificate.pem -passout pass:drftpd -out config/drftpd.key
    rm key.pem certificate.pem

If you want to download files that are already on the site, copy a few releases from your real slaves now, to the same
place below `site`: `/MP3/Some.Release` goes to `~/try/slave/site/MP3/Some.Release`. The files of one release can be on
several slaves. Copy them with their times (`cp -Rp` or `rsync -a`).

Tell the master about the slave, with FTP (`127.0.0.1` is the address that the slave comes from):

    SITE ADDSLAVE try
    SITE SLAVE try ADDMASK *@127.0.0.1

And start it, in a second terminal:

    cd ~/try/slave
    ~/drftpd-6.0/build/native/drftpd-slave

It ends when it loses the master. Start it again whenever you have restarted the master.

`SITE SLAVES` now shows `try` as online. When your FTP client runs on another machine, tell the master which address it
can reach the slave at: `SITE SLAVE try SET pasv_addr <address>`.

If your `slaveselection.conf` or `diskselection.conf` names slaves, uploads may not go to `try` until you add it
there.

A Java slave of 5.0 works as well, and the C++ slave also works with a Java master of 5.0. Neither has been tested
with 4.x.

## 6. Use it like your site

Use the FTP client and the scripts that you always use. This is what we would like to know about, most useful first:

- [ ] The log after the start, and `SITE DOCTOR`: is there an error or a warning that you do not expect?
- [ ] `SITE USER <name>` for a few users: the same credits, ratio, groups and statistics as on the real site?
- [ ] Listings: the same directories, owners, sizes and dates? Can a normal user see and do the same as before, with
      your `perms.conf`?
- [ ] Upload a release with an `.sfv`: status bar, missing files, race results.
- [ ] Download it again, with TLS and without, active and passive, and resume a broken transfer.
- [ ] FXP with another site.
- [ ] Rename, delete, nuke and unnuke, `SITE PRE`, requests.
- [ ] The plugins that you use: do they do the same as before, with your settings?
- [ ] Your own scripts and tools that read the replies or `logs/`.
- [ ] Let it run for some days, over midnight, and at the end of the month if you have trials. Does the memory (`top`)
      stay level?

Plugins that you wrote in Java, or have from somewhere else, do not work in 6.0. They have to be ported to the
[C++ interface](../native/README.md#plugins).

## 7. IRC

Do this last, and in a channel of its own: the bot reports what happens on the test site.

In `~/try/master/config/plugins/irc.conf`:

- `nick`, `user` and `name`: others than those of the real bot. Do not use its account for NickServ or SASL, either.
- `server.1.host` and the other lines of your network: as in your real bot, or a network for tests.
- `channel.1`: a test channel. Remove or change the other channels. Do the same in `irc.announce.conf`, if you have one.
- `blowfish.enable=false`, for a first try. With Blowfish the bot only joins a channel that has a `blowkey`, and your
  IRC client needs the same key.
- `activated=true`

Restart the master, then the slave. The bot should join, answer `!help` after you identified yourself with
`/msg <nick> !ident <user> <password>`, and report an upload. Please check TLS, your network's services and Blowfish with
your keys, because that has never run on a real network.

## 8. Tell us

Good news helps, too: "works for a week, 40 slaves, 2 million files" is worth a report.

- Problems and results: [issues](https://github.com/drftpd-ng/drftpd/issues), with `6.0` in the title.
- Anything that lets somebody do what they should not be able to: report it privately, see
  [SECURITY.md](../SECURITY.md).

Please add the first line of `logs/master.log` (it has the version), the system (`uname -sm`), the lines from the log
around the problem, and the lines of the configuration that belong to it. For more detail in the log, set `log.debug=true`
in `master.conf` or `slave.conf` and restart. Issues are public: take out addresses, passwords, keys, and the names
of users and releases first.

## 9. End the test

Stop both programs with Ctrl+C and delete `~/try`. If you gave the test machine new firewall rules, or the test bot an
account on IRC, remove them. On the real site nothing has changed.
