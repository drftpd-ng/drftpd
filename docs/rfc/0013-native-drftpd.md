# RFC: DrFTPD 6.0 in C++

2026-12-25

## Summary

DrFTPD 6.0 replaces the Java code with C++20, one part at a time, starting with the slave. Each step runs against the parts that are still Java, so there is a working DrFTPD at every point and no single big switch.

- **Status:** Draft, for discussion
- **Addresses:** -
- **Scope:** master, slaves and the bundled plugins. Branch `6.0`, based on `5.0`; new code in `native/`. 4.x and 5.x stay Java.

## Motivation

- **Fewer dependencies.** A slave needs a Java 25 runtime and more than ten libraries today. The C++ slave needs OpenSSL and zlib, which every Linux distribution ships and updates.
- **Performance.** Less CPU per transferred byte, and far less memory.

## Background

Lines of Java in the 5.0 branch, without tests:

| Part | Lines |
| --- | --- |
| Master core | 47,700 |
| Common | 7,600 |
| Slave core | 5,200 |
| Plugins (sitebot 12,400, zipscript 12,200, imdb 5,100, srr 4,200, archive 3,600, links 3,500, find 3,400, others) | 68,700 |

There are another 60,000 lines of tests. The slave is under 5% of the code but does all file transfers. The master and the plugins are the bulk of the work.

Master and slave talk over one TLS connection, with Java's object serialization as the format. The format is documented and the set of classes on this connection is small and fixed, so C++ can speak it.

### Measured

The C++ slave of this branch against the Java slave of 5.0, both with a Java 5.0 master. One 4-core Xeon at 2.6 GHz running Linux, files on a RAM disk, client and slave on the same machine, checksums on, the Java slave with the heap settings that DrFTPD ships (1 GB). One transfer at a time of 1 GiB; median of three after a warm-up, two runs in opposite order.

| | Java | C++ |
| --- | --- | --- |
| CPU per GiB, plain upload | 1.09 to 1.10 s | 0.77 to 0.82 s |
| CPU per GiB, plain download | 1.07 to 1.23 s | 0.54 to 0.56 s |
| CPU per GiB, TLS upload | 1.57 to 1.61 s | 1.10 to 1.11 s |
| CPU per GiB, TLS download | 1.57 to 1.69 s | 1.05 to 1.13 s |
| Speed of one TLS transfer | 605 to 665 MB/s | 885 to 927 MB/s |
| Memory after start | 153 MB | 10 MB |
| Memory after these transfers | 592 to 753 MB | 11 MB |
| Start until the master accepts it | 1.7 s | 0.4 s |

What this does not show: on a 1 Gbit/s line both slaves fill the line, and the gain is CPU and memory, not speed. Slow disks hide the difference in the same way. Many transfers at once were tested for correctness, not measured.

Sending the list of 100,000 existing files at slave start took about two minutes with either slave, because the master is the slow side. `CommitManager.add()` searches its whole queue of unsaved files for each new file, so the time grows with the square of the number of files. That can be fixed in Java, in 5.x, without waiting for 6.0.

## Proposal

### Order

1. **Slave core.** Done as a first version in `native/`: transfers, TLS, disk selection, the file list at start, SFV and zip checks. It works with the Java 5.0 master.
2. **The rest of the slave**: the slave halves of zipscript (FLAC, MP3), mediainfo, imdb, srr and speedtest-net. Done: a site can replace its slaves without losing a feature.
3. **Master core**: file system and its storage, users and groups, slave manager, FTP commands, `perms.conf`, sections, events. It speaks the same slave protocol, so it can be tested with Java and C++ slaves. Done as a first version, with the interface for plugins; without `SITE FAIRNESS` and most searches, which follow with the plugins that use them.
4. **Plugins**, the most used first: zipscript, dupecheck, autonuke, jobs and mirror, statistics, sitebot; then the others. They are part of the master program. Done: zipscript, autonuke, statistics, jobs, mirror, archive, autofreespace, find, imdb, links, mediainfo, nukefilter, request, rulescheck, speedtest, speedtest.net, srr, traffic, trial and tvmaze, except their IRC messages, which come with the sitebot.
5. **A new wire format.** Once no Java part is left on the connection, a small binary format replaces Java serialization. Master and slave of different versions then agree on a protocol version when they connect.

A 6.0.0 release comes after step 4. Until then the versions from this branch are for testing.

### Dependencies

| Java | C++ |
| --- | --- |
| Java 25 runtime | none |
| JSSE, Bouncy Castle, Spring Security Crypto | OpenSSL 3 |
| log4j, commons-*, guava and similar | own code or the standard library |
| Apache HttpClient | own small HTTP client on OpenSSL (`native/src/http.cpp`) |
| json-io, gson | own small JSON reader and writer |
| Lucene (file index) | none: the master has the whole file system in memory, and looks up names there |
| jflac, isoparser | own readers of the few fields that are used |

### Site data

6.0 reads the files of a 5.0 site as they are: `.conf` files, users and groups with their password hashes, slaves and the file system in `userdata/`. The JSON there holds Java class names, but no more than a reader can handle. The Lucene index is neither read nor changed. The first start of a release will make a backup; the test versions do not do that yet. Upgrading from 4.x goes through 5.0.

### Plugins

The bundled plugins become part of the program and are turned on and off in the configuration, as today. Java plugins from third parties cannot run in a C++ master. For them there is a small, versioned interface for plugins as shared libraries, which authors can port their plugins to (decided 2026-12-26). It is one header, `native/include/drftpd/plugin.h`, with `native/plugins/example.cpp` as an example. A plugin that was built for another version of the interface is refused at start.

A plugin can add commands, run before and after other commands, listen to events, do work at regular times, add entries to listings, use files, users and slaves, and keep data of its own with a file or a user. It cannot send requests of its own to a slave: that needs a part on the slave too, and is left until a plugin needs it. The interface can change until 6.0.0, with what the bundled plugins turn out to need.

### Checks

Every converted part has unit tests, and is run next to the Java part with the same input; the results must be the same. For the wire format a test reads each message with the real Java classes. Sanitizer builds (address, undefined behaviour, threads) are part of the checks, since C++ does not have the memory safety that Java gives.

## Configuration

`config/plugins.conf` names the C++ plugins that the master loads. One new key in `slave.conf`, only of use during the conversion: `slave.allow_missing_protocols` (default `false`) lets the C++ slave go online although a plugin of the master wants an extension that is not converted yet.

## Upgrade / compatibility

- C++ slaves work with a 5.0 master, next to Java slaves. A 4.x master is not supported.
- The C++ master works with Java slaves too, and the Java master can read what it wrote.
- Going back from the C++ slave to the Java slave is possible at any time: the files on disk and the configuration are the same.
- Linux first; macOS and the BSDs should follow with little work. Windows is question 2.

## Security considerations

C++ gives up Java's memory safety in a program that is open to the network. Against that: input from the network goes through length-checked readers with limits on size, nesting and number of objects; the wire reader is tested with damaged input; raw pointers and manual memory management are avoided; and tests run with sanitizers. The master was also run with some 400,000 random and damaged FTP commands; a fuzzer that is part of the build should follow before the first release.

## Alternatives considered

- **Rewrite everything, then switch.** Nothing usable for a long time, and all mistakes show up at once.
- **Master first.** The largest part with the most plugins, and it does not touch the transfers, where the speed is.
- **GraalVM native image.** Removes the Java runtime with little work, but keeps the Java libraries and brings the transfers no gain. Plugins that are found at run time need extra work.
- **C.** Works for the slave. For the master, with its strings, maps and plugins, C++ is shorter and leaves fewer chances for memory errors.

## Test plan

See "Checks". Before the first test release: a slave on a real site for some weeks, next to Java slaves.

## Open questions

1. ~~What happens to third-party plugins?~~ Decided: a C++ plugin interface, see [Plugins](#plugins). The other choices were no plugins from outside, and a script language such as Lua; Lua can still be added on top of the interface.
2. Is Windows support needed? The Java version has `.bat` files. A Windows port means another set of code for files and sockets, and testing on it.
3. When does 5.x stop getting new features? As long as it gets them, they must be written twice.
