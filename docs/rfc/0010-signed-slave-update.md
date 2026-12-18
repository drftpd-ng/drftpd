# RFC: Slave updates distributed by the master

2026-12-17

## Summary

Let the master hand new slave builds to its slaves, as the old `URLBootStrap` did, with **zero-touch provisioning (ZTP)**:
- a new slave box goes from a bare OS to serving files with one installer run and no per-slave configuration;
- every later update installs itself with no human action.

Everything is self-hosted. The site operator builds DrFTPD, and the master distributes it. No project or third-party key is involved.

Trust follows the master/slave relationship that already exists: a slave runs what its master sends, as long as it really is its master. This RFC makes that link sound and makes the install safe:
- each slave has its own TLS key and checks the master's certificate, and the master pins each slave's certificate;
- the master sends a manifest with the size and SHA-256 of every file, and the launcher checks the installed files against it at every start;
- sequence numbers only grow, so an old bundle cannot be replayed;
- a build that crashes at start is rolled back automatically.

Sites that also want protection against a compromised master can turn on an optional **hardened mode**, in which slaves also require manifests signed by an offline site key (see 11).

Provisioning follows Secure Zero Touch Provisioning for network devices ([RFC 8572](https://www.rfc-editor.org/rfc/rfc8572)): the device ships with a trust anchor (here, the master's certificate), finds its server, and pulls its configuration and code.

- **Status:** Draft. Revised after Chris's review on IRC: self-hosted only, with no project keys; trust comes from the master/slave TLS link, with a separate key on each slave; signatures are optional.
- **Addresses:** the old `URLBootStrap`, removed in the 2020 reorganisation (5236f340f). Chris asked for it back (IRC, 2026-12-17).
- **Step 1:** PR #736, which makes the slave report its version in the handshake.
- **Companion PR:** gives each slave its own TLS key (see Prerequisites).
- **Scope:**
  - a small slave launcher;
  - a bundle format;
  - a master-to-slave transfer;
  - `SITE` commands.

  Nothing changes for sites that do not enable it.

## Motivation

Today, upgrading a site means copying the new jars to every slave by hand and restarting each slave in step with the master. On sites with many slaves, often reached only over SSH, this is slow and error-prone, and half-upgraded sites are common:
- the master refuses a slave that lacks one of its plugins (`SrrProtocol`, for example);
- mixed versions fail in ways that are hard to read.

Adding a slave is just as manual. Someone has to:
- copy the jars;
- write `slave.conf`;
- generate a key;
- run `SITE ADDSLAVE` and `SITE SLAVE ... ADDMASK`;
- export and copy the master's certificate.

PR #736 makes the versions visible. This RFC removes the manual steps: adding a slave becomes "run the site installer", and upgrading becomes "put the new bundle on the master".

The old `URLBootStrap` solved the convenience problem and nothing else, which is why this RFC puts security first.

## Background

### What URLBootStrap did

```java
URL[] urls = { new URL(args[0]) };
URLClassLoader cl = new URLClassLoader(urls);
cl.loadClass(args[1]).getMethod("main", String[].class).invoke(...);
```

At each start, the slave loaded its classes straight from a URL, usually plain `http://` on the master. There was no hash, no signature and no version check. Anyone who could change the file or sit on the network path got code execution on every slave.

### How a slave starts and connects today (5.0)

- `slave.sh` / `slave.bat` start the JVM with `build/*.jar` and `lib/*.jar` on the classpath and run `org.drftpd.slave.Slave`.
- The slave connects to the master over TLS. The master checks the slave's address against its masks and can pin the slave's certificate (`SITE SLAVE <name> SET fingerprint`).
- The slave checks the master's certificate only with `master.ssl.verification_mode=certificate`. The default, `none`, logs a warning at startup.
- The README tells operators to generate `drftpd.key` on the master and copy it to every slave. Each slave then holds the master's private key.
- Next comes the protocol handshake. The master lists the protocol extensions it loaded, and the slave must have all of them or it is refused. Since #736 the slave also sends its DrFTPD and Java versions.
- The master then sends commands, and the slave answers. A command the slave does not know gets `... - Operation Not Supported`. The master already relies on this to detect old slaves for `sysinfo`.

## Threat model

A slave already trusts its master: the master decides what it stores, deletes and serves. This RFC keeps that trust and does not add a second one. The master decides which bundle its slaves run.

| Attacker | Must not be able to |
|---|---|
| A network attacker between master and slave | Pose as the master, or change or inject a bundle |
| Someone with a copy of a slave's files (stolen box, leaked backup) | Pose as the master to other slaves |
| Someone who changes the installed files on a slave's disk, without root | Get the changed files run |
| A master that offers an older bundle again (replay or mistake) | Downgrade a slave |
| A bundle that crashes at start | Leave the slave down |
| Code running inside the slave process (a slave bug, a malicious jar) | Change what the slave will run at its next start |
| A compromised slave | Affect the master or other slaves through this feature |
| Someone who steals an enrollment token | Join more than one slave, join under another name, or join after the token expired |
| Someone who gets a copy of the site installer | Join the site (the installer holds no secret) |

**A compromised master is trusted by design** in the default mode. It can make its slaves run its code. This is the master/slave trust the site already accepts, but it does add code execution to what such a master can do. Sites that do not accept this use hardened mode (see 11), or leave updates off. In hardened mode, a compromised master can no longer get code installed.

These attackers are out of scope:
- **Holders of the site signing keys at or above the threshold** (hardened mode). Offline keys and a 2-of-2 threshold reduce this risk; they do not prevent it.
- **Local root or administrator on the slave.** They can already do anything.

The design is defence in depth. **Each layer must hold even when the others have failed:**
- **The verified TLS link, with separate keys,** protects everything that travels.
- **Privilege separation** protects the installed code from the slave process itself.
- **The launcher's checks at every start** protect against changes made on disk.

## Prerequisites

The launcher refuses to enable updates unless all of these hold. The site installer sets them up, so nobody has to do it by hand.

1. **The slave checks the master's certificate.** `master.ssl.verification_mode=certificate`, with the master's **public** certificate (`drftpd.pem`) copied as `config/master.pem`. The launcher refuses to enable updates with `verification_mode=none`.
2. **Each slave has its own TLS key**, generated on the slave by `genkey` or by the site installer. The slave never gets a copy of the master's `drftpd.key`. The launcher refuses to enable updates when the slave's key is the master's own key (the same public key as in `config/master.pem`).
3. **The master pins each slave's certificate fingerprint** (`SITE SLAVE <name> SET fingerprint`). The master offers updates only to slaves with a pinned certificate.
4. **The install is split between two accounts** (see 3). The installer creates them.
5. **The slave filters what it reads from the master** to the classes of the protocol (PR #736).

**Why separate keys matter.** Today's README has every slave use a copy of the master's `drftpd.key`. With remote updates, that copy becomes a master key: anyone with one slave's files (a stolen box, a backup) could pose as the master and push code to every slave. With its own key, a slave holds only the master's public certificate, which lets nobody pose as the master.

The companion PR does the groundwork:
- `genkey` also writes `drftpd.pem` and prints the certificate's fingerprint;
- the README no longer tells operators to copy `drftpd.key` to slaves;
- the master and the slave log a WARN when a slave uses the master's key.

## Proposal

### 1. Trust: the master, over a verified link

The master decides which bundle its slaves run. The slave checks two things:
- that it really talks to its master (see Prerequisites);
- that the files it runs are exactly the ones the master sent.

**The manifest.** Each bundle has a manifest listing every file with its size and SHA-256 (see 2). The master sends it over the verified TLS link. The slave checks every file it receives against it. The launcher keeps it with the installed version and checks the files against it again at every start, so files changed on disk after the install are caught.

**Sequence numbers.** Each manifest has a sequence number that only grows. A slave refuses a sequence that is not higher than the highest it ever installed, so an old bundle cannot be replayed, not even by the master.

No signing key is needed in this mode. Hardened mode (see 11) adds signatures for sites that do not want to trust the master with code.

### 1a. Zero-touch provisioning of a new slave

This works like SZTP (RFC 8572):
- the **site installer** plays the role of the device's factory trust anchor;
- the **site profile** plays the role of the "onboarding information";
- the **enrollment token** is the one-time proof that this box may join.

**The site installer.** It is built on the master with `tools/make-site-installer`, and rebuilt when the profile changes. It is one file, `drftpd-slave-installer-<site>.sh` (a `.zip` with a PowerShell script on Windows), and contains:
- the launcher;
- the current bundle;
- the master's **public** certificate (`drftpd.pem`);
- the **site profile**:
  - master host and port;
  - the update channel;
  - the root directory pattern (default `/srv/drftpd/<slave>`).

It holds **no secret**. It can be stored on a web server, in an Ansible role or in a cloud-init file. A copy lets nobody join the site, which needs a token.

**How the installer is protected.** In the default mode, nothing inside the installer proves that it came from the operator. Its integrity rests only on how the operator distributes it: over SSH, from a private Ansible repository, or from an HTTPS server they control. Someone who can change the installer on its way to a new box can make that one box run their code and connect to another master. They cannot join the real site or reach the other slaves. A changed installer could also steal the token, but the token is single use and short-lived, and the new box's failed join is visible. In hardened mode, the profile and the bundle are signed by the site key, and the installer checks them (see 11).

**The enrollment token.** It is the only per-slave value. The master issues it:
- `SITE SLAVE TOKEN <name> [hours]` gives one token;
- `SITE SLAVE TOKENS <prefix> <count> [hours]` gives a batch for automation, with names `<prefix>01`, `<prefix>02`, and so on.

A token is:
- random (256 bits);
- **single use**;
- **bound to one slave name**;
- **short-lived** (default 24 hours);
- stored on the master only as a hash.

It authorizes joining this master. It has no effect on which code runs. Provisioning tools pass it in the environment (`DRFTPD_ENROLL=<token>`) or in a file that is deleted after use.

**First boot.** One command, run as root or administrator once:

```
DRFTPD_ENROLL=<token> sh drftpd-slave-installer-<site>.sh
```

The installer then:
1. **Checks the installer itself:** every bundle file against the manifest. This catches a damaged download, not a deliberate change. In hardened mode it also checks the signatures of the profile and of the manifest.

   If any check fails, it stops before changing anything.
2. Creates the two accounts and the directory layout with the right owners and permissions (see 3), and installs the launcher and the bundle as the owner account.
3. Writes `slave.conf` from the profile, and the master's certificate as `config/master.pem`, with `master.ssl.verification_mode=certificate`. The master's certificate is **pinned** from the installer, so there is no trust on first use. It sets the slave name from the token, and `update.min_sequence` to the sequence of the bundle it installs.
4. **Generates the slave's own TLS key pair on the box.** The private key never leaves the box. The installer never carries a copy of `drftpd.key`.
5. Installs and starts the service (systemd unit, or a Windows service), then wipes the token from the environment and from disk.

**The slave's first connection.**
- The slave checks the master's certificate against `config/master.pem`, then presents its token and its new certificate over TLS.
- If the token is valid, the master:
  - creates the slave (as `SITE ADDSLAVE` does);
  - **pins the slave's certificate fingerprint**;
  - adds a mask for the address it connects from;
  - burns the token;
  - logs it, and announces it if the sitebot is on.
- From then on, the slave is identified by its pinned certificate. The token is never needed again.

**What the master refuses:**
- a token that was already used, has expired, or is bound to another name;
- a slave name that already exists with another pinned certificate;
- a slave whose certificate is the master's own.

Each refusal is logged with the reason, and the token is not burned by a refused attempt from another name.

### 2. The bundle

A bundle is a zip with this layout:

```
manifest.json
files/build/<name>.jar
files/lib/<name>.jar
```

In hardened mode it also holds one `sig.<keyid>` file per signature (see 11).

The operator builds DrFTPD, then runs `tools/make-slave-bundle` on the build directory. The tool writes the manifest, runs the jar checks below, and makes the zip. It takes the next sequence after the highest bundle in `updates/`, unless the operator gives one.

`manifest.json` holds these fields:

| Field | Meaning |
|---|---|
| `format` | `1` |
| `version`, `commit` | The DrFTPD version and git commit of the build |
| `sequence` | An integer that only grows. A slave refuses a sequence that is not higher than the highest it ever installed. |
| `min_sequence` | The rollback floor. Once this bundle is installed, the slave never runs a version below it, not even through a local rollback. |
| `channel` | For example `5.0`. The slave only accepts bundles of its configured channel. |
| `created` | A date, for information only. It is never checked, so a wrong clock cannot stop a slave. |
| `min_java` | The minimum Java feature version, for example `25` |
| `files` | For each file: `dir` (`build` or `lib` only), `name`, `size`, `sha256` |

The manifest is limited to 1 MiB and parsed with one strict parser, which refuses duplicate keys. The same parser is used by the slave's accept check and by the launcher. A bundle is identified in logs and in the bad list by the SHA-256 of its `manifest.json`.

#### What a bundle can contain

Only `.jar` files for `build/` and `lib/`:
- **File names** must match `^[A-Za-z0-9][A-Za-z0-9._-]*\.jar$`: no path separators, no path traversal.
- **No `Class-Path` attribute** in any jar's `META-INF/MANIFEST.MF`. That attribute would make the JVM load other files that were never checked. The bundle tool refuses such jars, and the launcher checks again at every start.

A bundle never contains:
- the launcher;
- scripts (`slave.sh`, `slave.bat`);
- JVM options (`slave.jvmoptions`);
- configuration (`slave.conf`, `config/`, keys, certificates).

Those stay under the operator's manual control.

#### Reading the zip

The zip is read through its central directory only. It is refused if it has:
- duplicate names;
- directory or symlink entries;
- any entry that is not `manifest.json`, a `sig.<16 hex>` file, or a file listed in the manifest.

There are caps on the number of entries and on the manifest size. Each file is unpacked only up to the `size` declared in the manifest: the first extra byte rejects the bundle, and the zip's own size fields are never trusted.

### 3. Two accounts: the slave cannot change what it will run next

The slave process must not be able to change its own future code. Otherwise any code running inside it could make itself permanent by rewriting an installed jar, its manifest, `current`, the state file or `slave.conf`. The install is therefore split between two accounts:

| Account | Owns and writes | Runs |
|---|---|---|
| **Owner** (for example `drftpd-owner`) | `launcher/`, `versions/`, `state.json`, `slave.conf`, `config/`, the scripts, `slave.jvmoptions` | Only the install step (see 5) |
| **Slave** (for example `drftpd`) | `staging/`, `status/`, `logs/`, the slave roots | The slave itself, under the launcher's `run` command |

For the slave account, everything the owner account writes is **read-only**.

On Linux with systemd:
- the unit runs `ExecStartPre=+/opt/drftpd/launcher install-staged` as the owner (the `+` prefix);
- then it runs `ExecStart=/opt/drftpd/launcher run` as `User=drftpd`.

The install step only checks and moves files; it never runs DrFTPD code. Windows is in the open questions.

The launcher refuses to start the slave:
- **as root or as an administrator**;
- **when the owner and slave accounts are the same.**

#### Permission checks, before each start

The launcher checks:
- every directory from the filesystem root down to the install directory;
- every file the slave reads at start:
  - the launcher jar;
  - the scripts;
  - `slave.jvmoptions`, `slave.conf` and `config/`, including the log4j configuration (it can write anywhere), the keystore and `master.pem`;
  - the version in use, with its manifest;
  - `state.json`;
  - the `java` binary.

The check is an allowlist:
- **Owner:** the owner account, root or SYSTEM, or Administrators.
- **Writers:** no one else, including through group bits, POSIX ACLs or Windows ACLs (`Authenticated Users`, `INTERACTIVE`, other named accounts, and the `WRITE_DAC`, `WRITE_OWNER` and `DELETE` rights).

#### Checking each file

Files are opened without following links (`NOFOLLOW_LINKS`). Only regular files with one hard link and the expected owner are accepted. A version directory with any entry that is not in its manifest is refused.

### 4. A small launcher that is never updated by this mechanism

The new module `drftpd-slave-launcher` is one jar with no dependencies, using only the JDK, and small enough to audit (a few hundred lines). It is updated only by hand, like `slave.sh`: updating the code that checks bundles through the channel it checks would be circular.

It has four commands:
- **`install-staged`** (owner account): checks a staged bundle and installs it (see 5).
- **`run`** (slave account): chooses the version, checks it, and runs it.
- **`install <bundle.zip>`** (owner account, phase 1): installs a bundle copied by hand, with the same checks.
- **`rollback`** and **`clear-bad <sequence>`** (owner account): local-only recovery (see 7).

At each start, `run`:
1. Reads `state.json` (see 6) and `versions/current`. When `current` is missing or invalid, it picks the highest version that is fully verified, marked healthy, and not below the rollback floor.
2. **Checks the prerequisites** when updates are enabled: `verification_mode=certificate`, and a slave key that is not the master's.
3. **Checks the version completely,** against the manifest installed with it:
   - in hardened mode, the manifest signatures, against `slave.conf`;
   - the channel;
   - the sequence against the floor;
   - no `Class-Path` attributes;
   - the size and SHA-256 of every file;
   - no extra files.

   Thanks to the two accounts, the files cannot change between this check and the moment the JVM loads them.
4. Builds the command of the child JVM itself:
   - the `java` binary of its own `java.home`, never `PATH` or `JAVA_HOME`;
   - `-cp` with the exact list of checked files, never `-jar` and never a wildcard;
   - a fixed main class;
   - a private `-Djava.io.tmpdir` per version, owned by the slave account, mode 0700, so that native libraries unpacked from jars cannot be swapped by other local users;
   - `-XX:+DisableAttachMechanism` and `-XX:-EnableDynamicAgentLoading`;
   - the lines of `slave.jvmoptions`, minus anything that changes the classpath, the module path, agents or the boot class path (refused, and logged).

   It clears `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS`, `CLASSPATH` and `LD_PRELOAD` from the child's environment, and logs that it did.
5. Runs the slave as a child process, so a crash or `System.exit` in the slave does not take the launcher down, and follows the trial (see 8).

### 5. Getting the bundle to the slave, and installing it

The bundle travels over the existing slave connection: there is no new port and no HTTP server. Its security rests on that connection: the slave checks the master's certificate, and the master pins the slave's (see Prerequisites).

1. The operator puts a bundle in `updates/` on the master. The master checks it against its manifest and the rules in 2, so mistakes show early.
2. `SITE SLAVE <name> UPDATE` or `SITE UPDATE SLAVES` (siteop only) offers the bundle, or the automatic rollout does (see 8a). The master sends **only the manifest** first (with its signatures, in hardened mode).
3. The slave checks the manifest **before it accepts any file data**:
   - updates are enabled;
   - in hardened mode, the signature threshold is reached;
   - channel and sequence are right;
   - `min_java` is met;
   - the total size is under `update.max_size` (default 256 MiB);
   - the free disk space is enough.

   If a check fails, the slave refuses with a clear reason, and the master shows it to the operator.
4. The master sends the files in chunks. The slave writes them **only** to its single staging slot, `staging/<sequence>/`. It checks each file's size and SHA-256, and drops the slot on any mismatch. The number of files and the bytes are capped by the manifest that was accepted.
5. The slave replies "staged". Nothing changes until it restarts.

At the next start, `install-staged` (owner account):
1. drops any staging slot whose sequence is not higher than the installed one;
2. checks the staged bundle again, completely;
3. copies it, never moves it, into `versions/<sequence>/` as owner-owned read-only files, together with its manifest, and checks the copy;
4. updates `state.json` and `versions/current` by writing a new file, calling fsync, renaming it, then calling fsync on the directory;
5. deletes the staging slot, and keeps the previous version and the last healthy one.

Because the files are copied, the slave account never owns a file that will run. Because versions sit side by side, no file is overwritten while it is in use, which matters on Windows.

**Old slaves:** slaves without this feature answer `Operation Not Supported`, and the master reports "this slave cannot be updated remotely". This is deliberately **not** a new protocol extension: the master refuses slaves that lack one of its extensions, so an extension would lock every older slave out.

### 6. State, anti-rollback and rollback floor

`state.json` (owner account, written the same way) records:
- `highest_installed`: the highest sequence ever installed;
- `floor`: the highest `min_sequence` seen, or `update.min_sequence` from `slave.conf`, whichever is higher;
- the list of bad bundles, by manifest SHA-256 and sequence.

Rules:
- **Fail closed:** if `state.json` is missing or corrupt while versions exist, the launcher refuses to start and asks for the operator, instead of starting from zero.
- **First install:** `update.min_sequence` is set when updates are enabled (the site installer sets it to the bundle it installs), so an old bundle cannot be the first one.
- **Jump limit:** one install may not raise the sequence by more than `update.max_sequence_jump` (default 1000). A mistake such as `sequence = 2^63` therefore cannot block every later update. Recovering from a jump that was let through is a local `reset-sequence` on the owner account.

### 7. Downgrades and local recovery

The master can never make a slave go back to an installed version or a bundle with a lower sequence. (In default mode a compromised master can still send old code as a new bundle with a higher sequence, since it can send any code; hardened mode stops that.)

On the slave, the owner account can:
- run **`launcher rollback`**, which goes back to the previous installed version that is at or above the floor;
- run **`launcher clear-bad <sequence>`**, which takes a bundle off the bad list.

Going below the floor needs `update.min_sequence` lowered in `slave.conf` **and** an explicit `--below-floor` flag. It is meant for an operator who knows a release is broken.

### 8. Trial and automatic rollback

A new version is on trial until its slave has **started cleanly**: the JVM is up, its configuration is loaded, and it has reached the point where it contacts the master. Reaching that point writes `status/started-<sequence>`.

What happens next depends only on **local** evidence:

| What happens | Result |
|---|---|
| The child exits, or crashes, before writing `started-<sequence>` | Local evidence that the build is broken. The launcher marks the bundle bad, switches back to the last healthy version at or above the floor, starts it, and reports the failure to the master at the next connection. |
| The master is unreachable, refuses the handshake, or restarts the slave during the trial | **Not** a reason to roll back. A master that is down, upgrading or misbehaving could otherwise force a good release back, or get it marked bad forever. The new version stays, and the slave keeps retrying as it does today. |
| The slave stays connected for `update.trial_seconds` (default 300) | The launcher records the version as healthy in `state.json`. |

### 8a. Automatic updates (zero touch after install)

A slave installs a bundle automatically once the master offers it. Nobody has to act on the slave. The master runs the rollout with the policy `auto`, the default (`update.policy` in `master.conf`):

1. **Master first.** The operator puts a new bundle in `updates/` on the master, or a build job puts it there. The master offers it to its slaves only once the master itself runs the same version, so the master never refuses its own updated slaves.
2. **Rolling, a few slaves at a time** (`update.parallel`, default 1):
   - the master stages the bundle on a slave;
   - it **drains** the slave: no new transfers are sent to it, and running transfers may finish (up to `update.drain_seconds`, default 600);
   - it tells the slave to restart. The launcher installs the staged bundle (see 5) and runs the trial (see 8);
   - the master waits for the slave to come back healthy and report the new version (#736) before moving to the next slave.
3. **The rollout stops by itself** when a slave rolls back. The master logs and announces which slave failed and why, and leaves the other slaves on the version they run.
4. **An update window** (`update.window`, for example `03:00-06:00`) restricts when the steps above may start.

With the policy `manual`, a bundle is staged but the restart waits for `SITE SLAVE <name> RESTART` or `SITE UPDATE SLAVES`.

### 9. Audit trail

Every step is logged on both sides with:
- the manifest's SHA-256;
- the sequence and version;
- in hardened mode, the key ids that signed it;
- the result: offered, refused (with the reason), staged, installed, started, healthy, rolled back, or marked bad.

The master cleans what slaves send before using it: control characters are removed and the length is capped. This is already done for the version strings of #736.

The sitebot can announce updates. This is off by default, and announcements never include file paths.

### 10. What the master can and cannot do

| | Default mode | Hardened mode |
|---|---|---|
| Choose which bundle slaves run | Yes | Only bundles signed by the site key |
| Replay an old bundle (lower sequence) | No | No |
| Send old code again under a new sequence | Yes (it can send any code) | Only if the site key signed it |
| Get a good release marked bad | No | No |
| Change installed files after the install | No | No |
| Withhold updates | Yes | Yes |

### 11. Optional hardened mode: signed manifests

Off by default. For sites that do not want a compromised master to be able to make slaves run its code.

- **The site key.** One or more Ed25519 keys, kept **offline** on a machine that is neither the master nor a slave. Two keys held by two people, with a threshold of 2, survive one stolen key.
- **Where the public keys live.** In `slave.conf` (`update.signed.key.<n>` and `update.signed.threshold`), owned by the owner account, so the slave process cannot change them. The site installer embeds them and writes them.
- **What is signed.** The exact bytes of `manifest.json`, so no canonical JSON is needed, with one `sig.<keyid>` file per signature in the bundle. The site profile is signed the same way.
- **What it changes.** The slave refuses a manifest that does not reach the threshold, when it is offered and again at every start. The installer refuses an unsigned profile or bundle. The master only relays the signatures.
- **Counting:** a signature counts once per **distinct trusted public key that verifies it**.
  - Keys are compared by their full bytes. `<keyid>` (the first 16 hex digits of the key's SHA-256) is only a hint for finding the key.
  - Duplicate keys in `slave.conf` are merged when the file is loaded.
  - A threshold higher than the number of distinct keys stops the launcher.
  - Keys that do not decode, are not canonical, or are of small order are refused at load. This blocks a mis-pasted all-zero key.
- **Rotation is manual.** To add or revoke a key, the owner account edits `slave.conf` on each slave, or the slave is reinstalled with a new installer. The master cannot change the keys.
- **What it does not cover:** a master that withholds updates, and stolen keys at or above the threshold.

The algorithm is Ed25519, which the JDK supports since 15, so no third-party crypto is needed. Keys can be created and signatures produced with stock OpenSSL on the offline machine:

```
openssl genpkey -algorithm ed25519 -out site.key
openssl pkeyutl -sign -inkey site.key -rawin -in manifest.json -out sig.<keyid>
# the public key line for slave.conf (raw 32-byte key, base64):
openssl pkey -in site.key -pubout -outform DER | tail -c 32 | base64
```

This was checked with OpenSSL 4.1 and JDK 25: the JDK's `Ed25519` `Signature` verifies these signatures, and a single changed byte fails. A small `tools/sign-slave-bundle` helper adds the signatures to a bundle made by `tools/make-slave-bundle`, and calls OpenSSL. The key never has to be on a networked machine.

## Configuration

With the site installer, **nothing is configured by hand**: `slave.conf` and `config/master.pem` are written from the installer.

The keys below exist so that sites that install by hand can still use the mechanism (phase 1), and so that the result of the installer can be checked.

`slave.conf`. Everything is off by default when the slave is installed by hand:

```
# Remote updates (RFC 0010). Off unless set to true; also needs
# master.ssl.verification_mode=certificate, the slave's own TLS key
# (never a copy of the master's drftpd.key) and the two-account install.
update.enabled=false
# Only bundles of this channel are taken.
#update.channel=5.0
# Lowest sequence accepted (set when enabling, raise after known-bad releases).
#update.min_sequence=0
#update.max_sequence_jump=1000
#update.max_size=256M
#update.trial_seconds=300
# Hardened mode (section 11): also require manifests signed by the site key.
# Keys are raw 32-byte Ed25519 public keys in base64.
#update.signed=false
#update.signed.key.1=<base64>
#update.signed.key.2=<base64>
#update.signed.threshold=2
```

`master.conf`:

```
#update.dir=updates
# auto: install on every slave once offered, one rolling step at a time.
# manual: stage only; the restart waits for an operator.
#update.policy=auto
#update.parallel=1
#update.drain_seconds=600
#update.window=03:00-06:00
```

## Upgrade / compatibility

- **Sites that do not enable it:** nothing changes. `slave.sh` still starts `Slave` directly.
- **Older slaves:** they keep connecting. The master detects that they cannot be updated and says so.
- **Moving a slave to the launcher:** this is a manual step, done once per slave:
  1. create the two accounts and set the ownership (a script is provided);
  2. install the launcher;
  3. give the slave its own TLS key with `genkey`, remove any copy of the master's `drftpd.key`, and pin the new fingerprint on the master;
  4. copy the master's `drftpd.pem` as `config/master.pem` and turn on `master.ssl.verification_mode=certificate`;
  5. set `update.min_sequence` in `slave.conf`;
  6. switch the service to the launcher.

  The first version under the launcher must itself be a bundle, installed with `launcher install`.
- **Plugins:** they are jars in the bundle like any other, so master and slaves stay in step.
- **Java:** it is not updated. With `min_java`, a slave refuses a bundle its JVM cannot run instead of crashing on it.

## Security considerations

- **What a slave runs.** A slave under the launcher runs only jars whose bytes match the manifest of the installed version. That manifest came from its master over a verified TLS link, and, in hardened mode, is signed by the site key. The checks are made:
  - by a launcher that this mechanism cannot update;
  - at every start;
  - on files that the slave account cannot write.
- **The TLS link.** The slave checks the master's certificate, and the master pins the slave's. Each slave has its own key, so a stolen slave lets an attacker pose as that one slave (until the operator removes its pin), never as the master.
- **A compromised master:**
  - **Default mode:** it can make its slaves run its code. This is the accepted master/slave trust (see Threat model).
  - **Hardened mode:** it cannot get unsigned code installed. It can only withhold updates, or send ones that slaves refuse.
  - In both modes, it cannot roll a slave back or get a good release marked bad: sequences are kept on the slave, and trial failures are judged on local evidence only.
  - This RFC does not cover the rest of what the master can already tell a slave to do. Hardening that connection is a prerequisite for phase 2.
- **Code running inside the slave** cannot make itself permanent: it cannot write the installed versions, their manifests, the state file, `slave.conf` or the launcher.
- **Rollback:**
  - `highest_installed` and the rollback floor block old bundles, even when the master offers them.
  - The jump limit stops one mistake from blocking every later update.
  - `channel` blocks bundles from another branch.
- **The site installer** holds no secret. In the default mode, its integrity rests on how the operator distributes it (see 1a). An enrollment token only lets one named slave join the master once. It never decides which code runs.
- **Hardened mode keys:**
  - A threshold of 2, with keys held by different people, survives one stolen key.
  - Rotation is manual and rare, done on each slave by the owner account or by reinstalling.
- **Bundle contents:** jars only, in fixed directories, with no `Class-Path`. There are no scripts, configuration, JVM options or keys, so a bundle cannot widen its own permissions or change what the launcher trusts.
- **Resource use:**
  - Size and free disk space are checked before any data is accepted.
  - There is one staging slot, with capped size and file count.
  - Staged files are never run: they are copied and checked before use.
- **A compromised slave** gains nothing from this feature: update data flows only from the master to the slaves, and the master never runs anything a slave sends.
- **What this does not protect against:**
  - a compromised master, in the default mode;
  - stolen site keys at or above the threshold, in hardened mode;
  - local root or administrator on the slave;
  - a slave that runs outside the launcher.

## Alternatives considered

- **Bring URLBootStrap back as it was.** It trusted the master and the network completely, over plain HTTP, with no check of the files. A verified TLS link with separate keys fixes the network part; the launcher fixes the rest.
- **Keep one `drftpd.key` shared by the master and every slave**, as today's README does. One leaked slave would let anyone pose as the master and push code to every slave.
- **Require signatures on every site** (the first draft of this RFC), with project and site key groups, offline root keys and automatic key rotation. It protects against a compromised master, but every site would have to handle signing keys, and project keys go against self-hosting. It is kept, much simplified, as the optional hardened mode.
- **The master signs bundles.** Its key would sit on the master, so it adds nothing over the verified TLS link: a compromised master signs whatever it wants.
- **JAR signing (`jarsigner`).** It signs jar entries, not the set of jars, so unsigned entries and extra jars stay possible. It has no anti-rollback, and its PKI is awkward for a small project.
- **Full TUF (The Update Framework).** The right model when the server is not trusted. It adds a large dependency and four metadata roles, which is far more than a site that trusts its master needs. Hardened mode borrows its thresholds and offline keys.
- **OS packages or Docker images.** Good for sites that use them, and nothing here prevents them. Many sites run slaves on plain boxes or on Windows.
- **Update the launcher through the same channel.** The code that checks bundles would become replaceable by what it checks.
- **One account with checks at every start.** Checks at start do not help when the slave process can change the files after the check. Two accounts are required.

## Test plan

**Unit tests (launcher and slave)**
- Manifest parsing:
  - unknown fields are ignored;
  - missing or duplicate fields are refused;
  - a manifest over 1 MiB is refused.
- Prerequisites:
  - a slave whose TLS key is the master's refuses to enable updates, and logs a WARN;
  - a slave with `verification_mode=none` refuses to enable updates.
- Policy:
  - a replayed bundle, with a sequence equal to or lower than the installed one, is refused;
  - a jump over the limit;
  - below the floor;
  - wrong channel;
  - `min_java`;
  - too big;
  - bad file names (`../x.jar`, `x.sh`, `a/b.jar`, empty, Unicode look-alikes);
  - a jar with `Class-Path`.
- Zip:
  - duplicate entries;
  - a symlink entry;
  - an extra entry;
  - a file longer than its declared size;
  - a zip bomb.
- Files:
  - a hash mismatch;
  - an extra or missing file;
  - a symlink;
  - a hard link;
  - the wrong owner.
- State:
  - corrupt or missing `state.json` fails closed;
  - writes are crash-safe (simulated kill between writing and renaming).
- Hardened mode:
  - an unsigned bundle is refused, when offered and at start;
  - valid, bad and truncated signatures;
  - an untrusted key;
  - threshold met and not met;
  - the same key listed twice, or signing twice (`sig.<id>` and `sig.<ID>`): counted once;
  - all-zero and small-order keys are refused;
  - a threshold higher than the number of keys is refused.

**Launcher tests, on a temporary directory with two test accounts (Linux CI)**
- Install, then switch `current`.
- A crash before `started` leads to a rollback and the bundle marked bad.
- A handshake refused during the trial causes **no** rollback.
- A file changed on disk after install is detected at the next start: the launcher refuses that version and falls back.
- The slave account cannot write anything the owner account owns.
- Permission checks:
  - group write, ACLs, and writable parent directories;
  - on Windows: `Authenticated Users`.
- The child JVM's environment is cleaned, and `slave.jvmoptions` cannot add agents or classpath entries.

**Test bed, JDK 25** (a master and two slaves under the launcher; the bed is restored afterwards)
- A valid bundle installs on both, one slave at a time, and #736's `SITE SLAVES MORE` shows the new version.
- A slave that uses the master's `drftpd.key` refuses to enable updates, and both sides log a WARN.
- A replayed bundle with a lower sequence is refused, and no file is written.
- A jar changed on a slave's disk after install is detected at the next start.
- A bundle whose slave exits at start is rolled back automatically, and the rollout stops.
- With the master stopped during the trial, the new version is kept.
- In hardened mode, an unsigned bundle is refused and a signed one installs.
- An old slave without the launcher is reported as "cannot be updated remotely" and stays connected.

**Review**
- An independent review of the launcher and of the checking code before the first release.
- A private security review of phase 2 (the transfer and the slave connection) before it is enabled anywhere.

## Phases

1. **Launcher and local install only.** `launcher install bundle.zip`, the two accounts, `run`, `rollback`, and the checks at every start. Useful on its own: copy a bundle over SSH, and the slave checks it. This tests all the checking code with no network part.
2. **Distribution by the master and automatic rolling updates.** The transfer, the rolling update, the drain, and the reports. It needs the companion PR (a separate TLS key on each slave). A private security review comes first.
3. **Zero-touch provisioning.** The site installer, enrollment tokens, and certificate pinning on first join.
4. **Optional hardened mode.** Signed manifests and profiles, the site key in `slave.conf`, and `tools/sign-slave-bundle`.

Each phase is a separate PR, with tests and a test bed run.

## Open questions

1. **Joining without a token.** Should a site profile be able to allow auto-registration by address mask, for example `10.0.0.0/24` on a private network, instead of a token? This is more zero-touch, but anyone on that network could join.
2. **Disk discovery.** Should the installer discover data disks (for example every mount under `/mnt/` with more than N GB free) and use them as roots, or only use the profile's root pattern?
3. **Windows.** Should the launcher support Windows slaves from phase 1, with a service account, a separate install step and ACL checks, or start with Linux?
