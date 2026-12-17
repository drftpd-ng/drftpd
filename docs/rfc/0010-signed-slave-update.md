# RFC: Signed slave updates distributed by the master

2026-12-17

## Summary

Let the master hand new slave builds to its slaves, as the old `URLBootStrap` did, with **zero-touch provisioning (ZTP)**:
- a new slave box goes from a bare OS to serving files with one installer run and no per-slave configuration;
- every later update installs itself with no human action.

One rule holds throughout: a slave runs only code signed by the keys anchored in the installer it came from. Neither a compromised master, a network attacker, a tampered download, nor a bug in the slave itself can change that.

The design follows Secure Zero Touch Provisioning for network devices ([RFC 8572](https://www.rfc-editor.org/rfc/rfc8572)): the device ships with a trust anchor, finds its server, and pulls its configuration and code, trusting neither the network nor the server, only signatures.

- **Status:** Draft.
- **Addresses:** the old `URLBootStrap`, removed in the 2020 reorganisation (5236f340f). Chris asked for it back (IRC, 2026-12-17).
- **Step 1:** PR #736, which makes the slave report its version in the handshake.
- **Scope:**
  - a small slave launcher;
  - a signed bundle format;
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
- The slave connects to the master over TLS. The master checks the slave's address against its masks and can pin the slave's certificate.
- The slave checks the master's certificate only with `master.ssl.verification_mode=certificate`. The default, `none`, logs a warning at startup.
- Next comes the protocol handshake. The master lists the protocol extensions it loaded, and the slave must have all of them or it is refused. Since #736 the slave also sends its DrFTPD and Java versions.
- The master then sends commands, and the slave answers. A command the slave does not know gets `... - Operation Not Supported`. The master already relies on this to detect old slaves for `sysinfo`.

## Threat model

| Attacker | Must not be able to |
|---|---|
| A compromised master (stolen box, malicious master plugin) | Make a slave run code it did not sign, or downgrade it |
| A network attacker between master and slave, or between the operator and a download site | Same |
| A tampered GitHub release asset or mirror | Run code |
| A replayed, correctly signed older bundle with a known bug | Downgrade a slave remotely |
| A correctly signed bundle that crashes at start | Leave the slave down |
| Code running inside the slave process (a slave bug, a malicious jar that was signed by mistake) | Change what the slave will run at its next start |
| A compromised slave | Affect the master or other slaves through this feature |
| Someone who steals an enrollment token | Join more than one slave, join under another name, or join after the token expired |
| Someone who gets a copy of the site installer | Join the site (the installer holds no secret) |

These attackers are out of scope:
- **Holders of signing keys at or above the threshold.** Offline keys and k-of-n thresholds reduce this risk; they do not prevent it.
- **Local root or administrator on the slave.** They can already do anything.

The design is defence in depth. **Each layer must hold even when the others have failed:**
- **Signatures** protect against everything that travels.
- **Privilege separation** protects the installed code from the slave process itself.
- **The launcher's checks at every start** protect against changes made on disk.

## Prerequisites

The launcher refuses to enable updates unless all three of these hold. The site installer sets them up, so nobody has to do it by hand. None of them is needed for the signatures to be sound; together they shrink what an attacker can reach in the first place.

1. **The slave checks the master's certificate.** The installer writes `master.ssl.verification_mode=certificate` and the master's certificate from the signed site profile.
2. **The install is split between two accounts** (see 3). The installer creates them.
3. **The slave filters what it reads from the master** to the classes of the protocol (PR #736).

## Proposal

### 1. Trust lives on the slave, not on the master

The master is only a **mirror**: it stores bundles and copies them to slaves. It is never trusted to say what is valid.

The slave trusts **key groups**, and each group has its own keys, threshold and sequence counter. Two kinds are expected, and a slave may trust both:
- **`project`**: the maintainers sign official builds.
- **`site`**: an operator who builds from source signs their own bundles and their site profile.

A bundle is accepted when the signatures of **one** trusted group reach that group's threshold. Groups do not mix: a project key and a site key never add up to a threshold of 2.

#### Where the trust comes from: anchors embedded at build time, rotated automatically

Nobody pastes keys into `slave.conf`.

- **Each group has a root key.** It is kept offline and used only to sign that group's **key list** (`keys.json`). Root public keys are **embedded in the launcher jar when it is built**, as apt keyrings and OS update clients do:
  - the project root comes with every official build;
  - the `site` root is added by the site installer (see 1a).
- **Release keys sign bundles.** They are listed in the group's `keys.json`, which is signed by the root with its own threshold, sequence and expiry.
- **Rotation is automatic.** A new `keys.json` travels with bundles. The launcher accepts it only when it is signed by the root and its sequence is higher, then uses the new key list. Adding, replacing or revoking a release key needs no action on any slave.
- **Rotating a root key** is the one rare event that needs a new launcher. The new root is signed by the old one, so slaves still pick it up automatically. Only a lost or stolen root key means reinstalling.

Signing keys stay **offline**, on a machine that is neither the master nor a slave. No key ever comes from the master: the master only relays `keys.json`, and its signatures are checked against the embedded roots.

### 1a. Zero-touch provisioning of a new slave

This works like SZTP (RFC 8572):
- the **site installer** plays the role of the device's factory trust anchor;
- the **site profile** plays the role of the signed "onboarding information";
- the **enrollment token** is the one-time proof that this box may join.

**The site installer.** It is built once per site, on the offline signing machine, with `tools/make-site-installer`. It is one file, `drftpd-slave-installer-<site>.sh` (a `.zip` with a PowerShell script on Windows), and contains:
- the launcher, with the project root and the site root embedded;
- the current signed bundle and the current `keys.json` files;
- the **site profile**, signed by the site group:
  - master host and port, and the master's TLS certificate fingerprint;
  - the update channel;
  - the root directory pattern (default `/srv/drftpd/<slave>`);
  - the update policy (see 8a).

It holds **no secret**. It can be stored on a web server, in an Ansible role or in a cloud-init file. A copy lets nobody join the site, which needs a token.

**The enrollment token.** It is the only per-slave value. The master issues it:
- `SITE SLAVE TOKEN <name> [hours]` gives one token;
- `SITE SLAVE TOKENS <prefix> <count> [hours]` gives a batch for automation, with names `<prefix>01`, `<prefix>02`, and so on.

A token is:
- random (256 bits);
- **single use**;
- **bound to one slave name**;
- **short-lived** (default 24 hours);
- stored on the master only as a hash.

It authorizes joining this master. It says nothing about which code runs: that is the signatures' job. Provisioning tools pass it in the environment (`DRFTPD_ENROLL=<token>`) or in a file that is deleted after use.

**First boot.** One command, run as root or administrator once:

```
DRFTPD_ENROLL=<token> sh drftpd-slave-installer-<site>.sh
```

The installer then:
1. **Checks the installer itself:**
   - the site profile's signature, against the embedded site root;
   - the bundle's signatures, against the group's `keys.json`, itself checked against the roots.

   If any check fails, it stops before changing anything.
2. Creates the two accounts and the directory layout with the right owners and permissions (see 3), and installs the launcher and the bundle as the owner account.
3. Writes `slave.conf` from the profile. It **pins the master's certificate** from the profile, so there is no trust on first use, and sets the slave name from the token.
4. Generates the slave's own TLS key pair on the box. The private key never leaves the box.
5. Installs and starts the service (systemd unit, or a Windows service), then wipes the token from the environment and from disk.

**The slave's first connection.**
- The slave presents its token over TLS. The master has pinned its certificate from the profile; the slave presents its new certificate.
- If the token is valid, the master:
  - creates the slave (as `SITE ADDSLAVE` does);
  - **pins the slave's certificate fingerprint**;
  - adds a mask for the address it connects from;
  - burns the token;
  - logs it, and announces it if the sitebot is on.
- From then on, the slave is identified by its pinned certificate. The token is never needed again.

**What the master refuses:**
- a token that was already used, has expired, or is bound to another name;
- a slave name that already exists with another pinned certificate.

Each refusal is logged with the reason, and the token is not burned by a refused attempt from another name.

### 2. The bundle

A bundle is a zip with this layout:

```
manifest.json
sig.<keyid>              (one file per signature)
files/build/<name>.jar
files/lib/<name>.jar
```

`manifest.json` holds these fields:

| Field | Meaning |
|---|---|
| `format` | `1` |
| `group` | The key group that must sign it, for example `project` or `site` |
| `version`, `commit` | The DrFTPD version and git commit of the build |
| `sequence` | An integer that only grows, counted per group. A slave refuses a sequence that is not higher than the highest it ever installed for that group. |
| `min_sequence` | The rollback floor. Once this bundle is installed, the slave never runs a version of that group below it, not even through a local rollback. |
| `channel` | For example `5.0`. The slave only accepts bundles of its configured channel. |
| `created`, `expires` | Dates. `expires` is checked only when a bundle is offered, never at start (see "Clocks and expiry"). |
| `min_java` | The minimum Java feature version, for example `25` |
| `files` | For each file: `dir` (`build` or `lib` only), `name`, `size`, `sha256` |

#### Signatures

- **Algorithm:** Ed25519, which the JDK supports since 15, so no third-party crypto is needed.
- **What is signed:** the exact bytes of `manifest.json`, so no canonical JSON is needed. The manifest is limited to 1 MiB and parsed with one strict parser, which refuses duplicate keys. The same parser is used by the slave's accept check and by the launcher.
- **Counting:** a signature counts once per **distinct trusted public key that verifies it**.
  - Keys are compared by their full bytes. `<keyid>` (the first 16 hex digits of the key's SHA-256) is only a hint for finding the key.
  - Duplicate keys in `slave.conf` are merged when the file is loaded.
  - A threshold higher than the number of distinct keys in its group stops the launcher.
  - Keys that do not decode, are not canonical, or are of small order are refused at load. This blocks a mis-pasted all-zero key.

Keys can be created and signatures produced with stock OpenSSL on the offline machine:

```
openssl genpkey -algorithm ed25519 -out release.key
openssl pkeyutl -sign -inkey release.key -rawin -in manifest.json -out sig.<keyid>
# the public key line for slave.conf (raw 32-byte key, base64):
openssl pkey -in release.key -pubout -outform DER | tail -c 32 | base64
```

This was checked with OpenSSL 4.1 and JDK 25: the JDK's `Ed25519` `Signature` verifies these signatures, and a single changed byte fails. A small `tools/sign-slave-bundle` helper builds the manifest from a build directory, runs the jar checks below, and calls OpenSSL. The key never has to be on a networked machine.

#### What a bundle can contain

Only `.jar` files for `build/` and `lib/`:
- **File names** must match `^[A-Za-z0-9][A-Za-z0-9._-]*\.jar$`: no path separators, no path traversal.
- **No `Class-Path` attribute** in any jar's `META-INF/MANIFEST.MF`. That attribute would make the JVM load other files that were never verified. The signing tool refuses such jars, and the launcher checks again at every start.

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

The slave process must not be able to change its own future code. Otherwise any code running inside it could make itself permanent by rewriting a verified jar, `current`, the state file or the trusted keys. The install is therefore split between two accounts:

| Account | Owns and writes | Runs |
|---|---|---|
| **Owner** (for example `drftpd-owner`) | `launcher/`, `versions/`, `state.json`, `slave.conf`, `config/`, the scripts, `slave.jvmoptions` | Only the install step (see 5) |
| **Slave** (for example `drftpd`) | `staging/`, `status/`, `logs/`, the slave roots | The slave itself, under the launcher's `run` command |

For the slave account, everything the owner account writes is **read-only**.

On Linux with systemd:
- the unit runs `ExecStartPre=+/opt/drftpd/launcher install-staged` as the owner (the `+` prefix);
- then it runs `ExecStart=/opt/drftpd/launcher run` as `User=drftpd`.

The install step only verifies and moves files; it never runs DrFTPD code. Windows is in the open questions.

The launcher refuses to start the slave:
- **as root or as an administrator**;
- **when the owner and slave accounts are the same.**

#### Permission checks, before each start

The launcher checks:
- every directory from the filesystem root down to the install directory;
- every file the slave reads at start:
  - the launcher jar;
  - the scripts;
  - `slave.jvmoptions`, `slave.conf` and `config/`, including the log4j configuration (it can write anywhere) and the keystore;
  - the version in use;
  - `state.json`;
  - the `java` binary.

The check is an allowlist:
- **Owner:** the owner account, root or SYSTEM, or Administrators.
- **Writers:** no one else, including through group bits, POSIX ACLs or Windows ACLs (`Authenticated Users`, `INTERACTIVE`, other named accounts, and the `WRITE_DAC`, `WRITE_OWNER` and `DELETE` rights).

#### Checking each file

Files are opened without following links (`NOFOLLOW_LINKS`). Only regular files with one hard link and the expected owner are accepted. A version directory with any entry that is not in its manifest is refused.

### 4. A small launcher that is never updated by this mechanism

The new module `drftpd-slave-launcher` is one jar with no dependencies, using only the JDK, and small enough to audit (a few hundred lines). It is updated only by hand, like `slave.sh`: updating the code that checks signatures through the channel it protects would be circular.

It has four commands:
- **`install-staged`** (owner account): checks a staged bundle and installs it (see 5).
- **`run`** (slave account): chooses the version, checks it, and runs it.
- **`install <bundle.zip>`** (owner account, phase 1): installs a bundle copied by hand, with the same checks.
- **`rollback`** and **`clear-bad <sequence>`** (owner account): local-only recovery (see 7).

At each start, `run`:
1. Reads `state.json` (see 6) and `versions/current`. When `current` is missing or invalid, it picks the highest version that is fully verified, marked healthy, and not below the group's rollback floor.
2. **Checks the version completely:**
   - the manifest signatures, against `slave.conf`;
   - the channel;
   - the sequence against the floor;
   - no `Class-Path` attributes;
   - the size and SHA-256 of every file;
   - no extra files.

   Thanks to the two accounts, the files cannot change between this check and the moment the JVM loads them.
3. Builds the command of the child JVM itself:
   - the `java` binary of its own `java.home`, never `PATH` or `JAVA_HOME`;
   - `-cp` with the exact list of verified files, never `-jar` and never a wildcard;
   - a fixed main class;
   - a private `-Djava.io.tmpdir` per version, owned by the slave account, mode 0700, so that native libraries unpacked from jars cannot be swapped by other local users;
   - `-XX:+DisableAttachMechanism` and `-XX:-EnableDynamicAgentLoading`;
   - the lines of `slave.jvmoptions`, minus anything that changes the classpath, the module path, agents or the boot class path (refused, and logged).

   It clears `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS`, `CLASSPATH` and `LD_PRELOAD` from the child's environment, and logs that it did.
4. Runs the slave as a child process, so a crash or `System.exit` in the slave does not take the launcher down, and follows the trial (see 8).

### 5. Getting the bundle to the slave, and installing it

The bundle travels over the existing slave connection: there is no new port and no HTTP server. Its security does not depend on that connection, because the slave checks everything against its own keys.

1. The operator puts a bundle in `updates/` on the master. The master checks its signatures against keys listed in `master.conf`. This check only reports mistakes early; slaves do not rely on it.
2. `SITE SLAVE <name> UPDATE` or `SITE UPDATE SLAVES` (siteop only) offers the bundle. The master sends **only the manifest and its signatures** first.
3. The slave checks the manifest **before it accepts any file data**:
   - updates are enabled;
   - a group threshold is reached;
   - channel and sequence are right;
   - the bundle has not expired (`expires`);
   - `min_java` is met;
   - the total size is under `update.max_size` (default 256 MiB);
   - the free disk space is enough.

   If a check fails, the slave refuses with a clear reason, and the master shows it to the operator.
4. The master sends the files in chunks. The slave writes them **only** to its single staging slot, `staging/<sequence>/`. It checks each file's size and SHA-256, and drops the slot on any mismatch. The number of files and the bytes are capped by the manifest that was accepted.
5. The slave replies "staged". Nothing changes until it restarts.

At the next start, `install-staged` (owner account):
1. drops any staging slot whose sequence is not higher than the installed one;
2. checks the staged bundle again, completely;
3. copies it, never moves it, into `versions/<sequence>/` as owner-owned read-only files, and checks the copy;
4. updates `state.json` and `versions/current` by writing a new file, calling fsync, renaming it, then calling fsync on the directory;
5. deletes the staging slot, and keeps the previous version and the last healthy one.

Because the files are copied, the slave account never owns a file that will run. Because versions sit side by side, no file is overwritten while it is in use, which matters on Windows.

**Old slaves:** slaves without this feature answer `Operation Not Supported`, and the master reports "this slave cannot be updated remotely". This is deliberately **not** a new protocol extension: the master refuses slaves that lack one of its extensions, so an extension would lock every older slave out.

### 6. State, anti-rollback and rollback floor

`state.json` (owner account, written the same way) records, for each key group:
- `highest_installed`: the highest sequence ever installed;
- `floor`: the highest `min_sequence` seen, or `update.min_sequence` from `slave.conf`, whichever is higher;
- the list of bad bundles, by manifest SHA-256 and sequence.

Rules:
- **Fail closed:** if `state.json` is missing or corrupt while versions exist, the launcher refuses to start and asks for the operator, instead of starting from zero.
- **First install:** the operator sets `update.min_sequence` when enabling updates, so a master cannot push an old signed bundle as the first one.
- **Jump limit:** one install may not raise the sequence by more than `update.max_sequence_jump` (default 1000). A single compromised key therefore cannot sign `sequence = 2^63` and block every later update. Recovering from a jump that was let through is a local `reset-sequence` on the owner account.

### 7. Downgrades and local recovery

The master can never cause a downgrade.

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
| The master is unreachable, refuses the handshake, or restarts the slave during the trial | **Not** a reason to roll back. A compromised or upgrading master could otherwise force a good release back, or get it marked bad forever. The new version stays, and the slave keeps retrying as it does today. |
| The slave stays connected for `update.trial_seconds` (default 300) | The launcher records the version as healthy in `state.json`. |

### 8a. Automatic updates (zero touch after install)

The signed site profile sets the policy. The default is `auto`:

1. **Master first.** The operator puts a new bundle in `updates/` on the master, or a scheduled job on the signing machine pushes it there. The master offers it to its slaves only once the master itself runs the same version, so the master never refuses its own updated slaves.
2. **Rolling, a few slaves at a time** (`update.parallel`, default 1):
   - the master stages the bundle on a slave;
   - it **drains** the slave: no new transfers are sent to it, and running transfers may finish (up to `update.drain_seconds`, default 600);
   - it tells the slave to restart. The launcher installs the staged bundle (see 5) and runs the trial (see 8);
   - the master waits for the slave to come back healthy and report the new version (#736) before moving to the next slave.
3. **The rollout stops by itself** when a slave rolls back. The master logs and announces which slave failed and why, and leaves the other slaves on the version they run.
4. **An update window** (`update.window`, for example `03:00-06:00`) restricts when the steps above may start.

With the policy `manual`, a bundle is staged but the restart waits for `SITE SLAVE <name> RESTART` or `SITE UPDATE SLAVES`.

### 9. Clocks and expiry

`expires` is checked when a bundle is **offered**, never when an installed version **starts**. An installed version past its date runs normally: the slave logs a WARN and reports "running bundle expired" in `SITE SLAVES MORE`.

So neither a site that has not been updated for a long time, nor a network attacker who moves the slave's clock, can stop a slave from starting.

`expires` keeps very old bundles from being offered. **It does not detect** a master that withholds updates: a slave cannot know a newer release exists unless something signed tells it so. Open question 5 covers a signed "latest release" notice that would.

### 10. Audit trail

Every step is logged on both sides with:
- the manifest's SHA-256;
- the group, sequence and version;
- the key ids that signed it;
- the result: offered, refused (with the reason), staged, installed, started, healthy, rolled back, or marked bad.

The master cleans what slaves send before using it: control characters are removed and the length is capped. This is already done for the version strings of #736.

The sitebot can announce updates. This is off by default, and announcements never include file paths.

## Configuration

With the site installer, **nothing is configured by hand**:
- `slave.conf` is written from the signed site profile;
- the trust anchors are inside the launcher.

The keys below exist so that sites that install by hand can still use the mechanism (phase 1), and so that the result of the installer can be checked.

`slave.conf`. Everything is off by default when the slave is installed by hand:

```
# Remote updates (RFC 0010). Off unless set to true; also needs
# master.ssl.verification_mode=certificate and the two-account install.
update.enabled=false
# Key groups. Keys are raw 32-byte Ed25519 public keys in base64.
#update.group.project.key.1=<base64>
#update.group.project.key.2=<base64>
#update.group.project.threshold=2
#update.group.site.key.1=<base64>
#update.group.site.threshold=1
# Only bundles of this channel are taken.
#update.channel=5.0
# Lowest sequence accepted (set when enabling, raise after known-bad releases).
#update.min_sequence=0
#update.max_sequence_jump=1000
#update.max_size=256M
#update.trial_seconds=300
```

`master.conf`:

```
#update.dir=updates
# Only to report invalid bundles early; slaves check by themselves.
#update.group.project.key.1=<base64>
```

## Upgrade / compatibility

- **Sites that do not enable it:** nothing changes. `slave.sh` still starts `Slave` directly.
- **Older slaves:** they keep connecting. The master detects that they cannot be updated and says so.
- **Moving a slave to the launcher:** this is a manual step, done once per slave:
  1. create the two accounts and set the ownership (a script is provided);
  2. install the launcher;
  3. add the keys and `update.min_sequence` to `slave.conf`;
  4. turn on `master.ssl.verification_mode=certificate`;
  5. switch the service to the launcher.

  The first version under the launcher must itself be a signed bundle, installed with `launcher install`.
- **Plugins:** they are jars in the bundle like any other, so master and slaves stay in step.
- **Java:** it is not updated. With `min_java`, a slave refuses a bundle its JVM cannot run instead of crashing on it.

## Security considerations

- **Running code needs the keys.** A slave under the launcher runs only jars whose bytes match a manifest signed by a trusted group at its threshold. Checking them needs no trust in anything that travels. The checks are made:
  - by a launcher that this mechanism cannot update;
  - at every start;
  - on files that the slave account cannot write.
- **A compromised master:**
  - It can refuse to send updates, or send invalid ones that slaves refuse.
  - It cannot get unsigned code installed by this mechanism.
  - It cannot roll a slave back or get a good release marked bad: trial failures are judged on local evidence only.
  - This RFC does not cover the rest of what the master can already tell a slave to do. Hardening that connection is a prerequisite for phase 2.
- **Code running inside the slave** cannot make itself permanent: it cannot write the installed versions, the state file, the keys or the launcher.
- **Rollback:**
  - The per-group `highest_installed` and the signed rollback floor block old bundles.
  - The jump limit stops one rogue key from blocking every later update.
  - `channel` blocks bundles from another branch.
- **Key compromise:**
  - Groups with `threshold=2` and keys held by different people survive one stolen key.
  - Revoking a release key is a new `keys.json` signed by the group root; slaves pick it up with the next bundle, with no action on any slave.
  - Root keys sign only key lists, are used rarely and stay offline. Losing a root key at its threshold means reinstalling the slaves with a new installer.
  - An enrollment token only lets one named slave join the master once. It never decides which code runs.
- **Bundle contents:** jars only, in fixed directories, with no `Class-Path`. There are no scripts, configuration, JVM options or keys, so a signed bundle cannot widen its own permissions or change what the launcher trusts.
- **Resource use:**
  - Size and free disk space are checked before any data is accepted.
  - There is one staging slot, with capped size and file count.
  - Staged files are never run: they are copied and checked before use.
- **A compromised slave** gains nothing from this feature: update data flows only from the master to the slaves, and the master never runs anything a slave sends.
- **Supply chain:** reproducible builds would let anyone check that a project-signed jar matches the tagged source (open question 7).
- **What this does not protect against:**
  - stolen keys at or above a threshold;
  - local root or administrator on the slave;
  - a slave that runs outside the launcher.

## Alternatives considered

- **Bring URLBootStrap back as it was.** It trusts the master and the network completely. That is the problem this RFC fixes.
- **Hashes pinned by the master.** The master is the party we do not want to trust.
- **JAR signing (`jarsigner`).** It signs jar entries, not the set of jars, so unsigned entries and extra jars stay possible. It has no anti-rollback and no expiry, and its PKI is awkward for a small project.
- **The master signs bundles.** Its key would sit on the most exposed machine.
- **Full TUF (The Update Framework).** This is the right model, and this RFC borrows from it: thresholds, rollback and freeze protection, and separated roles. A full implementation would add a large dependency and four metadata roles for a feature used by a few dozen sites. The bundle format leaves room to adopt TUF, including its timestamp role, later.
- **OS packages or Docker images.** Good for sites that use them, and nothing here prevents them. Many sites run slaves on plain boxes or on Windows.
- **Update the launcher through the same channel.** The code that checks signatures would become replaceable by what it checks.
- **One account with checks at every start.** Checks at start do not help when the slave process can change the files after the check. Two accounts are required.

## Test plan

**Unit tests (launcher and slave)**
- Manifest parsing:
  - unknown fields are ignored;
  - missing or duplicate fields are refused;
  - a manifest over 1 MiB is refused.
- Signatures:
  - valid, bad and truncated signatures;
  - an untrusted key;
  - threshold met and not met;
  - the same key listed twice, or signing twice (`sig.<id>` and `sig.<ID>`): counted once;
  - signatures from two groups do not add up;
  - all-zero and small-order keys are refused;
  - a threshold higher than the number of keys is refused.
- Policy:
  - a sequence equal to or lower than the installed one;
  - a jump over the limit;
  - below the floor;
  - wrong channel;
  - expired when offered, and expired at start (WARN only);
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

**Launcher tests, on a temporary directory with two test accounts (Linux CI)**
- Install, then switch `current`.
- A crash before `started` leads to a rollback and the bundle marked bad.
- A handshake refused during the trial causes **no** rollback.
- A file changed after install makes the launcher refuse to start and fall back.
- The slave account cannot write anything the owner account owns.
- Permission checks:
  - group write, ACLs, and writable parent directories;
  - on Windows: `Authenticated Users`.
- The child JVM's environment is cleaned, and `slave.jvmoptions` cannot add agents or classpath entries.

**Test bed, JDK 25** (a master and two slaves under the launcher; the bed is restored afterwards)
- A valid bundle installs on both, and #736's `SITE SLAVES MORE` shows the new version.
- A bundle signed by an unknown key is refused, and no file is written.
- An old sequence is refused.
- A bundle whose slave exits at start is rolled back automatically.
- With the master stopped during the trial, the new version is kept.
- An old slave without the launcher is reported as "cannot be updated remotely" and stays connected.

**Review**
- An independent review of the launcher and of the checking code before the first release.
- A private security review of phase 2 (the transfer and the slave connection) before it is enabled anywhere.

## Phases

1. **Launcher and local install only.** `launcher install bundle.zip`, the two accounts, `run`, `rollback`. Useful on its own: copy a signed bundle over SSH, and the slave checks it. This tests all the checking code with no network part.
2. **Distribution by the master and automatic updates.** The transfer, the rolling update, the drain, and the reports. A private security review comes first.
3. **Zero-touch provisioning.** The site installer, the signed site profile, enrollment tokens, and certificate pinning on first join.
4. **Project-signed releases.** The project root and release keys, the signing procedure, and ideally reproducible builds.

Each phase is a separate PR, with tests and a test bed run.

## Open questions

1. **Project keys.** Who holds the project root and release keys, and with what thresholds? For example a root at 2-of-3 and release keys at 2-of-2.
2. **Timing of project releases.** Should project-signed releases be part of 5.0, or only `site` groups (own builds) at first?
3. **Joining without a token.** Should a site profile be able to allow auto-registration by address mask, for example `10.0.0.0/24` on a private network, instead of a token? This is more zero-touch, but anyone on that network could join.
4. **Disk discovery.** Should the installer discover data disks (for example every mount under `/mnt/` with more than N GB free) and use them as roots, or only use the profile's root pattern?
5. **Freeze detection.** Should a short-lived signed "latest release" notice (TUF's timestamp role) let slaves warn when the master withholds an update?
6. **Windows.** Should the launcher support Windows slaves from phase 1, with a service account, a separate install step and ACL checks, or start with Linux?
7. **Reproducible builds.** Should they be required before any project-signed release?
