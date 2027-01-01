<h1 align="center">
  <a href="http://drftpd.org/"><img src="https://github.com/drftpd-ng/drftpd-ng.github.io/blob/2611e3c1010b6c3c9185a542fb6075eb3c697128/docs/resources/logo.jpg" alt="DrFTPD"></a>
</h1>
<p align="center">
  <a href="https://github.com/drftpd-ng/drftpd/actions/workflows/maven-build-upload-dependency-graph-artifacts.yml" alt="Build"><img src="https://github.com/drftpd-ng/drftpd/actions/workflows/maven-build-upload-dependency-graph-artifacts.yml/badge.svg?branch=master" /></a>
  <a href="https://github.com/drftpd-ng/drftpd/wiki/Documentation" alt="Documentation"><img src="https://img.shields.io/badge/Documentation-RTFM-orange.svg" /></a>
</p>

## About DrFTPD
DrFTPD is a Distributed FTP server written in Java, it's unique because it doesn't handle transfers like normal FTP servers.
DrFTPD is set up with a master and a collection of file transfer slaves that handle the file transfers, you can have as many file transfer slaves as you like.
Some names that could be used to describe this is ftp site merger, ftp cluster, ftp grid or multi site bnc, but the only accurate term is "distributed ftp daemon."

What is unique with DrFTPD is that it works with existing FTP client software, you can use the FTP client application you're used to and make site-to-site (FXP) transfers with normal FTP servers.
The only exception to DrFTPD is with passive (PASV) mode. For this the client needs to support the PRET command. PRET is already supported in several of the most widely used FTP clients.
You can often do without PASV mode unless you are behind a firewall which you don't have access to or you need to FXP with another DrFTPD server or a server which doesn't support PASV.

If you merge 10*1gbit sites, you don't get a 10gbit site but you get a 10x1gbit site. What this means is that the aggregate bandwidth is 10gbit but a single transfer will never go above 1gbit.

DrFTPD's approach to the file system and file transfers is what makes it unique. Each file can, and will, end up on a different transfer slave.

DrFTPD uses transfer slaves for all file storage and transfers, it supports but doesn't require a file transfer slave to be run locally.
The master therefore uses very little bandwidth. FTP control connection, data connections for file listings and instructions to the slaves, are the only operations that consume bandwidth on the master.

The master has a filelist that keeps track of which slaves have which files and information about those files. A file can exist on multiple slaves for redundancy and more bandwidth.

When a slave is started, it gathers a filelist and sends the entire list to the master.
The master merges this list with its existing file list and makes sure that it's in sync with its existing file list by adding and removing files to its own list.
Because the master doesn't have any files locally, modifications to the virtual filesystem cannot be done easily from outside of the DrFTPD application.

Neither the master nor the slaves need root privileges. The virtual filesystem contained on the master of which slaves files reside on is the authoritative source for information about the files.
Items like lastModified, size, user, and group, are all kept on the master.
The slave does however require exclusive write access to the storage area, otherwise it will become unsynced with the master filelist and errors can occur.

The slave is kept thin/dumb and isn't told anything about users. It simply processes the instructions that are given to the master and knows nothing about the ftp protocol.
This is an advantage as it simplifies administration of the slaves.

## How to get started

### Requirements

DrFTPD 5.0 installation requires a number of steps before you can utilize the software to its full extent.
To give an overview of the installation process the different steps are listed below in this section.

On the master you will need to:
- Install Java JDK or OpenJDK 25 (LTS, update 25.0.5 or a later 25.0.x recommended), Apache Maven, Git

On the slaves you will need to:
- Install Java SE or OpenJDK 25 (LTS, update 25.0.5 or a later 25.0.x recommended).
- Optional: install MediaInfo, the command line version (CLI). Without it the slave works, but there is no media info (video, audio, subtitles) for the files on it. The Docker image contains it
  - Set `deps.install=true` in `config/slave.conf`: `slave.sh` (`slave.bat`) then installs it by itself at the start, with the package manager of the system. `install-deps.sh` tells how to allow this with sudo for a slave that does not run as root
  - Or run `./install-deps.sh` for Linux, macOS and FreeBSD or `install-deps.bat` for Windows in the slave's directory, once per slave. It shows the command for your system and asks before it runs it (`--yes`: don't ask, `--dry-run`: only show it)
  - Or run the command yourself:
    - Debian, Ubuntu: `apt-get install mediainfo`
    - Fedora: `dnf install mediainfo`. RHEL, Rocky, Alma: the same, after enabling [EPEL](https://docs.fedoraproject.org/en-US/epel/)
    - openSUSE: `zypper install mediainfo`
    - Arch: `pacman -S mediainfo`
    - Alpine: `apk add mediainfo`
    - macOS (Homebrew): `brew install media-info`
    - macOS (MacPorts): `port install mediainfo`
    - FreeBSD: `pkg install mediainfo`
    - Windows: `winget install --id MediaArea.MediaInfo --exact` (`MediaArea.MediaInfo.GUI` is the version with a window, which does not work here), `choco install mediainfo-cli` or `scoop install mediainfo`
  - Or see https://mediaarea.net/en/MediaInfo
  - `SITE DOCTOR` on the master shows which slaves have it
  - Set `mediainfo.required=true` in `config/slave.conf` if a slave without it must not connect

## Which version

- **5.0.0-beta1** (Java 25) is the first beta of 5.0, for testing. This README describes it. Try it on a copy of your data first.
- **4.0.18** (Java 17) is the latest stable release. To install it, follow the README of that release instead of this one: https://github.com/drftpd-ng/drftpd/blob/4.0.18/README.md

All releases and their notes: https://github.com/drftpd-ng/drftpd/releases

Upgrading an existing 4.x site to 5.0: read the "Upgrading to 5.0" part of [UPGRADING.txt](UPGRADING.txt) first (Java 25, backup, search index rebuild). Upgrade the master and all slaves together.

## Beta version (5.0.0-beta1)

### Git

Clone the project from https://github.com/drftpd-ng/drftpd.git

Git:
- Run `git clone https://github.com/drftpd-ng/drftpd.git`
- Run `cd drftpd`
- Run `git checkout tags/5.0.0-beta1`

### Compile

Maven:
- Upgrade only: run `mvn clean`. It removes the jars of the old version, which must not stay next to the new ones. If DrFTPD runs from another directory, also empty its `lib` and `build` before you copy the new ones (see [UPGRADING.txt](UPGRADING.txt))
- Run `mvn validate`
- Run `mvn install` (or `mvn -T 6 install` on a PC with 6 or more cores: it builds several modules at the same time, which is faster)

Check generated runtime directory

The version comes from `<revision>` in the root `pom.xml` (or `-Drevision=...`) and the git commit is added when building from a git checkout. See [docs/RELEASING.md](docs/RELEASING.md) for the release procedure.

### Master

- Copy .dist files to .conf only if you change the settings from config and plugins folders (at least `master.conf`)
- Optional: Run `./genkey.sh` for Linux or `genkey.bat` for Windows (if you want to use SSL (Master & Slave)). It creates `drftpd.key` (private) with a random password, exports the public certificate to `drftpd.pem`, and prints the fingerprint and the config lines: add `ssl.keystore.password` to `master.conf` and set the existing `slavemanager.ssl.keystore.password` to the same password. Move `drftpd.key` to `config/` and keep it on the master only, never copy it to a slave. Options: `-p <password>` (`-p drftpd` for the old default), `-n <hostname>`, `-d <days>`, `-f` to replace an existing key, `-- <keytool options>` to pass options to keytool (`genkey.sh` only)
- Optional (SSL, FXP): to check the certificate of the other site on SSCN / CPSV data connections (off by default, any certificate is accepted), set `ssl.data.verification_mode=certificate` and `ssl.data.fingerprint.1=SHA256:<fingerprint>` in `master.conf` (directory listings) and in every `slave.conf` (file transfers), see `UPGRADING.txt`
- Run `./master.sh` for Linux or `master.bat` for Windows
- Connect to `127.0.0.1:2121` with `drftpd:drftpd`
- Execute remote commands: `SITE ADDSLAVE SLAVENAME` and `SITE SLAVE SLAVENAME ADDMASK *@IP.MASK`
- Optional: Create Master Service (`systemd`, `sc.exe` ...)

### Slave

- Copy .dist files to .conf only if you change the settings from config folder (at least `slave.conf`)
- Optional (SSL): Run `./genkey.sh` or `genkey.bat` on the slave itself, so it has its own `drftpd.key` (never copy the master's `drftpd.key` to a slave), move it to `config/` and use the printed `slave.conf` lines. Do not use `-n` on a slave: the name would be shown to every client that connects to it for a transfer, and nothing checks it
- Optional (SSL): Copy only `drftpd.pem` from the master to the slave's `config/` as `master.pem`, and set `master.ssl.verification_mode=certificate` and `master.ssl.certificate_authorities.1=config/master.pem` in `slave.conf`
- Optional (SSL): On the master, pin the slave's certificate with `SITE SLAVE SLAVENAME SET fingerprint SHA256:<fingerprint>` (printed by genkey on the slave)
- Run `./slave.sh` for Linux or `slave.bat` for Windows
- Optional: Create Slave Service (`systemd`, `sc.exe` ...)

## Development version
### Git

Clone the project from https://github.com/drftpd-ng/drftpd.git

Git:
- Run `git clone https://github.com/drftpd-ng/drftpd.git`
- Run `cd drftpd`
- Run `git checkout 5.0` (5.0 development branch, Java 25; `master` is the 4.0.x line, Java 17)

Upgrading an existing 4.x site to 5.0: read the "Upgrading to 5.0" part of [UPGRADING.txt](UPGRADING.txt) first (Java 25, backup, search index rebuild).

### Compile

Maven:
- Upgrade only: run `mvn clean`. It removes the jars of the old version, which must not stay next to the new ones. If DrFTPD runs from another directory, also empty its `lib` and `build` before you copy the new ones (see [UPGRADING.txt](UPGRADING.txt))
- Run `mvn validate`
- Run `mvn install` (or `mvn -T 6 install` on a PC with 6 or more cores: it builds several modules at the same time, which is faster)

Check generated runtime directory

### Master

- Copy .dist files to .conf only if you change the settings from config and plugins folders (at least `master.conf`)
- Optional: Run `./genkey.sh` for Linux or `genkey.bat` for Windows (if you want to use SSL (Master & Slave)). It creates `drftpd.key` (private) with a random password, exports the public certificate to `drftpd.pem`, and prints the fingerprint and the config lines: add `ssl.keystore.password` to `master.conf` and set the existing `slavemanager.ssl.keystore.password` to the same password. Move `drftpd.key` to `config/` and keep it on the master only, never copy it to a slave. Options: `-p <password>` (`-p drftpd` for the old default), `-n <hostname>`, `-d <days>`, `-f` to replace an existing key, `-- <keytool options>` to pass options to keytool (`genkey.sh` only)
- Optional (SSL, FXP): to check the certificate of the other site on SSCN / CPSV data connections (off by default, any certificate is accepted), set `ssl.data.verification_mode=certificate` and `ssl.data.fingerprint.1=SHA256:<fingerprint>` in `master.conf` (directory listings) and in every `slave.conf` (file transfers), see `UPGRADING.txt`
- Run `./master.sh` for Linux or `master.bat` for Windows
- Connect to `127.0.0.1:2121` with `drftpd:drftpd`
- Execute remote commands: `SITE ADDSLAVE SLAVENAME` and `SITE SLAVE SLAVENAME ADDMASK *@IP.MASK`
- Optional: Create Master Service (`systemd`, `sc.exe` ...)

### Slave

- Copy .dist files to .conf only if you change the settings from config folder (at least `slave.conf`)
- Optional (SSL): Run `./genkey.sh` or `genkey.bat` on the slave itself, so it has its own `drftpd.key` (never copy the master's `drftpd.key` to a slave), move it to `config/` and use the printed `slave.conf` lines. Do not use `-n` on a slave: the name would be shown to every client that connects to it for a transfer, and nothing checks it
- Optional (SSL): Copy only `drftpd.pem` from the master to the slave's `config/` as `master.pem`, and set `master.ssl.verification_mode=certificate` and `master.ssl.certificate_authorities.1=config/master.pem` in `slave.conf`
- Optional (SSL): On the master, pin the slave's certificate with `SITE SLAVE SLAVENAME SET fingerprint SHA256:<fingerprint>` (printed by genkey on the slave)
- Run `./slave.sh` for Linux or `slave.bat` for Windows
- Optional: Create Slave Service (`systemd`, `sc.exe` ...)

Pre-releases (beta versions, for example `5.0.0-beta1`) are listed on https://github.com/drftpd-ng/drftpd/releases.

### For dev (debug only)
## Git

Clone the project from https://github.com/drftpd-ng/drftpd.git

Git:
- Run `git clone https://github.com/drftpd-ng/drftpd.git`
- Run `cd drftpd`
- Open `pom.xml` from .dev folder with IntelliJ IDEA Community
- IntelliJ:
Run `mvn package`

#### Master 
Create new Application via Run -> Edit Configurations

- Name: `Master`
- JDK: `java 25 SDK of 'drftpd-dev' module`
- Main class: `org.drftpd.master.Master`
- eg. Working Directory: `C:\Users\Administrator\Documents\GitHub\drftpd\runtime\master`
- eg. Environment variables: `DRFTPD_CONFIG_PATH=C:\Users\Administrator\Documents\GitHub\drftpd\runtime\master`
- Use `org.drftpd.master.Master`

Start debug Master

#### Slave 
Create new Application via Run -> Edit Configurations

- Name: `Slave`
- JDK: `java 25 SDK of 'drftpd-dev' module`
- Main class: `org.drftpd.slave.Slave`
- eg. Working Directory: `C:\Users\Administrator\Documents\GitHub\drftpd\runtime\slave`
- eg. Environment variables: `DRFTPD_CONFIG_PATH=C:\Users\Administrator\Documents\GitHub\drftpd\runtime\slave`

Start debug Slave

## Docker (experimental)
The images are built for `linux/amd64` and `linux/arm64`. For a step by step guide with Docker Compose, see [docs/docker.md](docs/docker.md).

Docker images are automatically built from git tags. You can view the available images here: https://github.com/drftpd-ng/drftpd/pkgs/container/drftpd

`master-latest` and `slave-latest` point at the latest final release (4.0.18, Java 17, until 5.0.0 is final). Beta versions only get their own tag: to run this beta, use `master-5.0.0-beta1` and `slave-5.0.0-beta1` instead of `master-latest` and `slave-latest` in the examples below.

The Docker images run in rootless mode. The mounted volumes must be writable by UID 1000.

A script is provided to initialize the config directory with the default config files. On first start of a container, set the entrypoint to run the initconfig script (see below). The config must be set as for a regular installation. The container can then be started with the default entrypoint.
One may also mount existing DrFTPD directories.

Example minimal compose file for the master:
```
  drftpd-master:
    image: ghcr.io/drftpd-ng/drftpd:master-latest
    environment:
      - JAVA_TOOL_OPTIONS=-Djdk.tls.acknowledgeCloseNotify=true -Xms3G -Xmx3G -XX:+UseG1GC -Dlog4j.configurationFile=config/log4j2-master.xml
    ports:
      - 1099:1099/tcp
      - 2121:2121/tcp
      - 50000-60000:50000-60000/tcp
    # Note: UID 1000 must have write access
    volumes:
      - /path/to/drftpd/master/config:/home/drftpd/master/config
      - /path/to/drftpd/master/index.bkp:/home/drftpd/master/index.bkp
      - /path/to/drftpd/master/logs:/home/drftpd/master/logs
      - /path/to/drftpd/master/userdata:/home/drftpd/master/userdata
    # Optional: initialize the config directory with the default config files
    #entrypoint: sh -c ./initconfig
```

Example minimal compose file for slaves:
```
  drftpd-slave:
    image: ghcr.io/drftpd-ng/drftpd:slave-latest
    environment:
      - JAVA_TOOL_OPTIONS=-Djdk.tls.acknowledgeCloseNotify=true -Xms1G -Xmx1G -XX:+UseG1GC -Dlog4j.configurationFile=config/log4j2-slave.xml
    ports:
      - 30000-33000:30000-33000/tcp
    # Note: UID 1000 must have write access
    volumes:
      - /path/to/drftpd/slave/config:/home/drftpd/slave/config
      - /path/to/drftpd/slave/logs:/home/drftpd/slave/logs
      - /path/to/drftpd/slave/site:/home/drftpd/slave/site
    # Optional: initialize the config directory with the default config files
    #entrypoint: sh -c ./initconfig
```

## Optional JVM options
- `-Dbytes.maxunit=M` : caps the largest unit used when DrFTPD formats sizes (`K`, `M`, `G`, `T`, `P` or `E`, case insensitive), e.g. `51200.0MB` instead of `50.0GB`. Unset by default (no cap). Invalid values are ignored. This is global: it affects IRC announcements and also FTP replies.
- `-Dbytes.binary=true` : use binary units (KiB, MiB, ...) instead of decimal ones (KB, MB, ...).

Add them to `master.jvmoptions`/`slave.jvmoptions` next to the start script (copy the `.jvmoptions.dist` example; it replaces the built-in JVM options and upgrades never overwrite it; `DRFTPD_JVM_OPTS` also works), or to `JAVA_TOOL_OPTIONS` when using Docker.

## Documentation (incomplete)
You can find the documentation online at: https://github.com/drftpd-ng/drftpd/wiki

## Support & Bug tracker
- ircs://irc.efnet.org:6697/drftpd - IRC support
- ircs://irc.efnet.org:6697/drftpd-devel - IRC support (too ;-))
- https://github.com/drftpd-ng/drftpd/issues - Bug tracker
