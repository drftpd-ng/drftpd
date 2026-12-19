# RFC: Signed slave updates, distributed by the master, with zero-touch provisioning

2026-12-17, revised 2026-12-19

## Summary

Let the master hand new slave builds to its slaves, as the old `URLBootStrap` did, with **zero-touch provisioning (ZTP)**:
- a new slave box goes from a bare OS to serving files with one installer run and no per-slave configuration;
- every later update installs itself, by default, with no human action.

Everything runs in **userland**. No step needs root: the slave installs, updates and restarts itself as the user that runs it.

The master distributes bundles, but it does not decide what is trusted. **Every bundle is signed with a release key that is not on the master**, and a slave refuses an unsigned bundle or one signed with an unknown or revoked key. Which release keys are trusted changes only with a signature by an **offline root key**, which signs nothing else. Around that:
- the slave checks the master's certificate, has its own TLS key, and the master pins it;
- the signed manifest lists the size and SHA-256 of every file, and the launcher checks the installed files against it at every start;
- sequence numbers only grow and a signed floor only rises, so neither a replay nor a compromised master can roll a slave back; only a revocation by the offline root key can lower them, back to what still-trusted bundles justify;
- a build that crashes at start is rolled back automatically.

Provisioning follows Secure Zero Touch Provisioning for network devices ([RFC 8572](https://www.rfc-editor.org/rfc/rfc8572)): the device ships with trust anchors (here, the first root public key, the trust chain that yields the release keys, and the master's certificate), finds its server, and pulls its configuration and code.

- **Status:** Draft. Revised after the maintainer's decisions of 2026-12-19 (see Decisions).
- **Addresses:** the old `URLBootStrap`, removed in the 2020 reorganisation (5236f340f), which the maintainer asked to bring back (IRC, 2026-12-17).
- **Step 1:** PR #736, which makes the slave report its version in the handshake and filters what the slave deserializes.
- **Companion PR:** gives each slave its own TLS key (see Prerequisites).
- **Scope:** a small slave launcher; a signed bundle format; a master-to-slave transfer; `SITE` commands; a site installer. Nothing changes for sites that do not use it.

## Decisions (2026-12-19)

Binding decisions from the maintainer, and the answers to the open points of his review that follow from them:

1. **Userland only.** No step needs root: no `ExecStartPre=+`, no system units, no second system account. The slave runs, installs and restarts itself as one user, from a `systemd --user` unit, a cron `@reboot` or launchd entry, or its own wrapper.
2. **`update.policy` defaults to `auto`.** Yes. This is acceptable because signatures are mandatory.
3. **Signatures are mandatory.** Bundles are signed with a release key that is not on the master. Turning verification off takes an explicit setting that is logged at ERROR at every start (see §9).
4. **Zero-touch provisioning requires signing.** Yes, always: the installer has no way to turn verification off.
5. **A master must not hold slaves on an old version forever.** Each signed bundle carries a `warn_after` date. Past it, the slave logs a WARN at every start and once a day, and reports it to the master, which shows it in `SITE SLAVES`. It is a warning, not a refusal, so a wrong clock cannot stop a slave (see §6).
6. **One account.** A compromised slave process is out of scope (see Threat model).

Answers to the open questions of the round-4 review:

7. **Folding the oldest ledger entries at the cap is fine** (was open question 4). The ledger stays capped at 1024 entries and folds the oldest into `floor_base` and `highest_base` (see §6); installs are not refused at the cap. A thief would need more than 1024 of its bundles installed on one slave before the revocation to make its values permanent; such a slave in practice started them, so it is reinstalled anyway, and otherwise the local `reset-sequence` undoes them (see §7).
8. **A root revocation keeps its `min_sequence`.** It counts in the floor after the recompute, so a root `revoke ... all` can still hold the floor at the last legitimate release (see §6).
9. **A root `retire` triggers a recompute** when it makes a ledger entry untrusted, the same as a root `revoke` (see §6).
10. **Every bundle carries the whole trust chain** in `trust.chain`, from its first statement (see §11).

Answer to the round-5 review:

11. **A root revocation names the legitimate releases it keeps.** A root-signed `revoke` or `retire` carries a `keep` list: the manifest SHA-256s of the project's own releases in the range it covers, taken from the release records in `docs/release-keys/`. Entries on it stay trusted, so a slave that ran legitimate releases in a revoked range keeps running them and recovers with the next bundle, and the reinstall rule applies only to started entries off the list, such as the thief's (see §6 and §11). A revocation without a keep list is allowed, for a range in which no release can be vouched for, and every slave that started a release in it is then reinstalled.

Maintainer's answers to the four round-4 questions (all agreed):

12. **Fail closed when a started entry becomes untrusted.** The launcher refuses to start and asks for a reinstall, rather than running on with an ERROR. It applies only to entries still untrusted once keep lists are applied, so in practice to the thief's bundles (see §6 and decision 11).
13. **`--replace-root` is a new explicit installer flag** for a slave that must move to a new root key after the old one was stolen; plain `--existing` never changes the root key (see Upgrade / compatibility).
14. **`reset-sequence` sets `floor_base` to 0,** so older legitimate versions can run again after it (see §7).
15. **Most slaves that started a thief bundle need a reinstall.** `run` installs and starts a bundle in one step, so a slave that received a thief bundle has usually started it; only one that received it without starting it recovers by itself (see §6).

Answer to the round-6 review:

16. **Several root statements covering one entry: every one must keep it.** A ledger entry stays kept only if **every** root statement that covers it lists it in `keep`; one covering root statement that does not list it is enough to count against it. "Covers" means the statement names one of the keys that verified the entry and the entry's `sequence` is in its range (see §6). The rule depends only on the set of statements applied, not on their order, so two slaves that applied the same chain in different bundles, and a recompute at start, give the same result. The consequence is deliberate: a later, wider root statement, such as `revoke {K1, all}` after `revoke {K1, from_sequence: 50, keep: [A, B]}`, must repeat A and B, or a slave that started A or B refuses to start and is reinstalled. `tools/sign-trust-statement` builds the list from the release records, so it includes them, and refuses to sign a statement that would drop a hash kept by an earlier root statement for the same key unless the release manager forces it for that hash (see §11, The keep list). "The latest statement decides" was not chosen: it would let a later statement quietly re-trust a release an earlier one had left out, and it makes the result depend on order. The same review point fixes what a root statement is: one with a valid signature by the root key at its point in the chain, whatever other signatures it carries, so a statement signed by both the root key and K is a root statement; a `self` statement is one whose only valid signature is by K, the key it names (see §11).

## Motivation

Today, upgrading a site means copying the new jars to every slave by hand and restarting each slave in step with the master. On sites with many slaves, often reached only over SSH, this is slow and error-prone, and half-upgraded sites are common:
- the master refuses a slave that lacks one of its plugins (`SrrProtocol`, for example);
- mixed versions fail in ways that are hard to read.

Adding a slave is just as manual: copy the jars, write `slave.conf`, generate a key, run `SITE ADDSLAVE` and `SITE SLAVE ... ADDMASK`, and copy the master's certificate.

PR #736 makes the versions visible. This RFC removes the manual steps: adding a slave becomes "run the installer with a token", and upgrading becomes "put the new signed bundle on the master".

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
- A command the slave does not know gets `... - Operation Not Supported`. The master already relies on this to detect old slaves for `sysinfo`.

## Threat model

A slave already trusts its master with data: the master decides what it stores, deletes and serves. This RFC does **not** extend that trust to code. Code is trusted only when the release key signed it.

| Attacker | Must not be able to |
|---|---|
| A network attacker between master and slave | Pose as the master, or change or inject a bundle |
| Someone who steals one release key | Add a key, retire or revoke another key, hide the stolen key's revocation from slaves, or stop installed versions from running (trust changes need the root key; see §11); or keep the floor it raised once the root key revokes it, on a slave that never started one of its bundles (the slave recomputes it, and the revocation's keep list keeps the legitimate releases in the revoked range trusted; see §6). A slave that started one must be reinstalled (see below) |
| A compromised master | Get unsigned code installed, roll a slave back, get a good release marked bad, or hold slaves on an old version without a visible WARN |
| Someone with a copy of a slave's files (stolen box, leaked backup) | Pose as the master to other slaves |
| Another local user on the slave box (not root, not the slave's account) | Change what the slave runs |
| A bundle that crashes at start | Leave the slave down |
| A compromised slave | Affect the master or other slaves through this feature |
| Someone who gets a copy of the installer or the site profile | Join the site (neither holds a secret) |
| Someone who steals an enrolment token (shell history, process list, cloud-init user-data read through the metadata service) | Join after the token was used or expired, join under another name, or join unnoticed. **Before** the real box uses it, a stolen token lets a rogue host join as that slave and receive uploads; see §1a for the mitigations. |
| Someone who changes a download of the release installer | Get it run by a site that checks it (see §1b) |

These are out of scope:
- **A compromised slave process** (a slave bug, a malicious plugin jar that was signed anyway). Everything runs as one account, so code inside the slave can change the launcher, the installed versions and the state. The launcher's checks at start catch damage and changes by other users, not by the slave itself.
- **Local root or administrator on the slave.**
- **Theft of a release key** before it is revoked: until then, the thief can sign bundles that slaves install. Each of them can also raise `sequence` and `min_sequence` by up to `update.max_sequence_jump`, so the floor climbs above every legitimate release. The thief cannot change which keys slaves trust, so a revocation signed by the root key reaches every slave that installs a later bundle. The slave then drops what the revoked bundles raised and recomputes `floor` and `highest_installed` from the bundles that are still trusted (see §6). That recovers, without a manual step, only a slave that installed the thief's bundles but never started them (see §6), including one that ran legitimate releases in the revoked range, since the revocation's keep list names those releases and they stay trusted (see §11). **A slave that started one of them ran the thief's code as the slave's own account**, which could have changed the launcher, `state.json` and `config/release-keys.json`; nothing on that slave can be trusted to recompute anything, so it **must be reinstalled**: a fresh install with a current installer and a new token, which also replaces its TLS key (see §6). Two of the thief's bundles that ran and passed their trial are also enough to push the last legitimate version out of `versions/`, since only the previous and the last healthy versions are kept (see §5): one more reason such a slave is reinstalled.
- **Theft of the root key.** Its holder decides which release keys are trusted. Recovery is a reinstall of every slave with a new installer (see §11).

## Prerequisites

The launcher refuses to enable updates unless all of these hold. The installer sets them up.

1. **The slave checks the master's certificate:** `master.ssl.verification_mode=certificate`, with the master's **public** certificate as `config/master.pem`.
2. **Each slave has its own TLS key,** generated on the slave. The launcher refuses to enable updates when the slave's key is the master's own key.
3. **The master pins each slave's certificate fingerprint.** The master offers updates only to pinned slaves.
4. **The root public key and at least one trusted, non-revoked release key** are in `config/release-keys.json`.
5. **The slave filters what it deserializes from the master** (PR #736's `MasterStreamFilter`), extended with the phase 2 classes (see §5).

**Why separate keys matter.** With a copy of the master's `drftpd.key`, anyone with one slave's files could pose as the master. Signatures stop such an impostor from installing code, but it could still take that site's uploads and send commands. With its own key, a slave holds only the master's public certificate.

The companion PR: `genkey` also writes `drftpd.pem` and prints the fingerprint; the README no longer tells operators to copy `drftpd.key`; both sides log a WARN when a slave uses the master's key.

## Proposal

### 1. Trust

- **Code:** a slave runs only files listed in a manifest signed by a trusted, non-revoked release key, or by a revoked or retired one when every root statement that covers that manifest names it in its keep list (see §6 and §11). The master only relays bundles and signatures; it holds no signing key.
- **Identity:** the slave checks the master's certificate, and the master pins the slave's. This decides who may connect and send data, not which code runs.
- **Freshness:** each manifest carries a `sequence` that only grows and a `min_sequence` floor that only rises. Both are signed, so a master cannot replay old code under a new number. The one exception is a revocation by the root key: the slave then recomputes both values from the bundles that are still trusted (see §6).

### 1a. Zero-touch provisioning of a new slave

**What the installer is made of.**
- The **release installer**: the launcher, the current signed bundle, the first root public key (the one the genesis anchor names, see §11), and the whole trust chain from its first statement, with the `self` statements, revocations included. The current root key and release keys are what that chain yields. It is the same for every site (see §1b).
- The **site profile**, a small file built on the master by `SITE SLAVE PROFILE` or `tools/make-site-profile`: master host and port, the master's **public** certificate, the update channel, and the root directory pattern (default `~/drftpd/<slave>`). It holds no secret.
- The **enrolment token**, the only per-slave value.

**The enrolment token.** The master issues it:
- `SITE SLAVE TOKEN <name> [minutes]` gives one token;
- `SITE SLAVE TOKENS <prefix> <count> [minutes]` gives a batch, named `<prefix>01`, `<prefix>02`, and so on.

A token is random (256 bits), **single use**, **bound to one slave name**, **short-lived** (default 60 minutes, at most 24 hours), and stored on the master only as a hash.

**Token exposure.** A token that leaks before it is used lets a rogue host join as that slave and receive the uploads sent to it. To keep that window small and visible:
- the installer reads the token **from a file or stdin, never from an environment variable or the command line**, so it does not land in shell history, `ps` output or `/proc/<pid>/environ`; the file is deleted after use;
- cloud-init user-data is readable by any local process through the metadata service, so a token passed that way should be issued with a short expiry right before the box boots, or fetched by the box from the provisioning system over its own authenticated channel;
- `SITE SLAVE TOKENS` with no argument lists **pending enrolments**: unused tokens, their expiry, and every join attempt with its address. Each join is logged and announced if the sitebot is on;
- when the real box finds its token already used, it stops with a clear error, and the master logs the second attempt next to the first, so the operator sees that a token was stolen and removes the rogue slave.

**First boot.** One command, run **as the user that will run the slave, never as root**:

```
sh drftpd-slave-installer-<version>.sh --profile site.profile --token-file token
# or: ... --token-file - < token
```

The installer:
1. **Checks itself:** the trust chain from the genesis anchor (see §11), then the bundle's signature against the key set that chain yields, then every file against the manifest. If a check fails, it stops before changing anything. There is no option to skip this.
2. Creates the directory layout under the user's home (or the profile's pattern), with mode 0700 directories.
3. Writes `slave.conf` from the profile, the master's certificate as `config/master.pem` with `master.ssl.verification_mode=certificate`, and `config/release-keys.json`. The master's certificate is pinned from the profile, so there is no trust on first use. The installed bundle is the first entry of the ledger, and its `sequence` and `min_sequence` seed `highest_installed` and the floor (see §6). The installer's trust chain, checked in step 1 from the genesis anchor, becomes the slave's applied chain (see §11).
4. **Generates the slave's own TLS key pair** on the box. The private key never leaves it.
5. Registers the slave to start at boot as that user: a `systemd --user` unit (it needs lingering, `loginctl enable-linger`, which most distributions allow for one's own account), else a cron `@reboot` entry, else launchd on macOS or a per-user scheduled task on Windows. It then starts the slave and deletes the token file.

**The slave's first connection.** The slave checks the master's certificate, then presents its token and its new certificate. If the token is valid, the master creates the slave (as `SITE ADDSLAVE` does), **pins its certificate**, adds a mask for its address, burns the token and logs it. From then on, the slave is identified by its pinned certificate.

The master refuses a token that was used, has expired or is bound to another name; a slave name that exists with another pinned certificate; and a slave whose certificate is the master's own. Each refusal is logged with the reason.

### 1b. Checking the installer itself

The release public keys ship inside the installer, so a site must check the installer before its first run:
- every release publishes the installer's **SHA-256** and a **detached signature** by the release key on the release page;
- the release is built from a **signed git tag**, and the genesis anchor, the root and release public keys and the signed trust statements are committed in the repository (`docs/release-keys/`), so they can be read from two independent places: the release page and the tagged source;
- every release also gets a **release record** in `docs/release-keys/releases/`, committed once the bundle is signed and repeated on the release page: version, channel, `sequence`, the SHA-256 of its `manifest.json`, the ids of the keys that signed it, and the signed tag. These records list every release manifest the project made, which is what a root revocation's keep list is built from (see §11);
- `tools/verify-installer` (a short shell script, also printed in the README) checks the SHA-256 and the signature with stock OpenSSL.

A site that builds DrFTPD itself creates its own root key and release key offline (see §11) and builds the installer with `tools/make-installer --release-key`, which embeds the root **public** key and the trust statements that add the release key; the launcher it builds carries the site's own genesis anchor (see §11). It then publishes the checksum to its own machines the same way it distributes the installer.

The site profile is not signed by the release key, since it is site-specific. A changed profile can point one new box at another master. That master still cannot make the box run unsigned code or code below the installer's floor, but it receives that box's uploads. Sites distribute the profile over SSH, a private repository or an HTTPS server they control.

### 2. The bundle

```
manifest.json
sig.<keyid>          (one or more)
files/build/<name>.jar
files/lib/<name>.jar
```

The release process builds DrFTPD, runs `tools/make-slave-bundle` on the build directory, which writes the manifest and runs the jar checks below, then signs it offline with `tools/sign-slave-bundle`.

`manifest.json` holds:

| Field | Meaning |
|---|---|
| `format` | `1` |
| `version`, `commit` | The DrFTPD version and the git commit of the signed tag |
| `sequence` | An integer that only grows, **one counter across all channels** of a release key |
| `min_sequence` | The rollback floor. Once this bundle is installed, the slave never runs a version below it, unless the root key later revokes this bundle's key for its sequence (see §6) |
| `channel` | For example `5.0`. The slave only accepts bundles of its configured channel |
| `created` | Information only, never checked |
| `warn_after` | A date. Past it, the slave WARNs that it runs an old release (Decision 5) |
| `min_java` | The minimum Java feature version, for example `25` |
| `files` | For each file: `dir` (`build` or `lib`), `name`, `size`, `sha256` |
| `trust` | `chain`: the **whole** trust chain, in order, from its first statement: the statements signed by a root key that add, retire or revoke a release key, or replace the root key. `self`: optional `self` statements, `retire` and `revoke` whose only valid signature is by the key they name (see §11). Each statement carries its own signatures (see §11) |
| `provenance` | The builder, the tag, and a link to the build provenance (see §12) |

The manifest is limited to 1 MiB and parsed with one strict parser that refuses duplicate keys, shared by the slave and the launcher. A bundle is identified in logs and in the bad list by the SHA-256 of its `manifest.json`.

**What a bundle can contain:** only `.jar` files for `build/` and `lib/`, with names matching `^[A-Za-z0-9][A-Za-z0-9._-]*\.jar$`, and no `Class-Path` attribute in any jar's `META-INF/MANIFEST.MF` (that attribute would make the JVM load unchecked files). Never the launcher, scripts, JVM options, configuration or keys.

**Reading the zip:** through its central directory only. It is refused if it has duplicate names, directory or symlink entries, or any entry that is not `manifest.json`, a `sig.<16 hex>` file, or a listed file. Entry count and manifest size are capped. Each file is unpacked only up to its declared `size`; the zip's own size fields are never trusted.

### 3. One account, and file hygiene

The slave, the launcher and the installed versions all belong to the one user that runs them. The launcher **refuses to run as root or as an administrator**.

Before each start, the launcher checks that the install directory, its parents, the version in use, `state.json`, `slave.conf`, `config/` and the `java` binary are not writable by other users (group or world bits, POSIX ACLs, Windows ACLs such as `Authenticated Users`). Files are opened without following links, and only regular files with one hard link are accepted.

This is **hygiene**: it stops other local users and mistakes. It is not a boundary against the slave process itself, which is out of scope.

### 4. A small launcher that is never updated by this mechanism

The new module `drftpd-slave-launcher` is one jar with no dependencies beyond the JDK, small enough to audit. It is updated only by a new installer run, never by a bundle: updating the code that checks bundles through the channel it checks would be circular.

Commands:
- **`run`**: installs any staged bundle, chooses the version, checks it, and supervises it;
- **`install <bundle.zip>`** (phase 1): installs a bundle copied by hand, with the same checks;
- **`rollback`**, **`clear-bad <sequence>`** and **`reset-sequence <n>`**: local recovery, run with the slave stopped (see §7).

At each start, `run`:
1. Reads `config/release-keys.json` and `state.json`, **recomputes `floor` and `highest_installed`** from them (see §6), then **installs a staged bundle,** if there is one with a higher sequence (see §5).
2. Reads `versions/current`. If `current` is missing or invalid, it picks the highest version that is fully verified, healthy and not below the floor.
3. **Checks the version completely:** the signature against the trusted, non-revoked keys, keep lists included (see §11); the channel; the sequence against the floor; no `Class-Path`; the size and SHA-256 of every file; no extra files.
4. Builds the child JVM's command itself: the `java` of its own `java.home`; `-cp` with the exact list of checked files; a fixed main class; a private `java.io.tmpdir` per version, mode 0700; `-XX:+DisableAttachMechanism`; and the lines of the operator's `slave.jvmoptions`. It clears `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS`, `CLASSPATH` and `LD_PRELOAD` from the child's environment. These are hygiene, not a boundary.
5. **JVM options sent by the master** (for example a heap size set in `master.conf`) come over the network, so they pass an **allowlist**, not a denylist. Only these are accepted, each matched by an exact pattern: `-Xms<size>`, `-Xmx<size>`, `-Xss<size>`, `-XX:MaxDirectMemorySize=<size>`, `-XX:+UseG1GC`, `-XX:+UseZGC`, `-XX:ActiveProcessorCount=<n>`. Anything else is refused and logged, including `-XX:OnError`, `-XX:OnOutOfMemoryError`, `-XX:VMOptionsFile`, `@argfiles`, `-javaagent`, `-agentlib`, `-agentpath`, `-Djava.library.path`, `-Dlog4j.configurationFile` and any other `-D`.
6. Before it starts a version for the first time, marks its ledger entry `launched` in `state.json` (see §6). Runs the slave as a child process, so a crash or `System.exit` does not take the launcher down, and follows the trial (see §8). A restart asked by the master is the child exiting with a reserved code; the launcher then goes back to step 1.

**No verified version left.** If no installed version passes step 3 (all damaged, all below the floor, or all signed only by revoked keys), the launcher does not start the slave. It exits with a clear error that names the reason and the fix: reinstall with a current installer, or `launcher install` a signed bundle. It never falls back to an unverified version.

### 5. Getting the bundle to the slave, and installing it

The bundle travels over the existing slave connection: no new port, no HTTP server.

1. The operator, or a build job, puts a signed bundle in `updates/` on the master. The master checks the signature and the rules in §2, so mistakes show early.
2. The automatic rollout (see §8a) or `SITE SLAVE <name> UPDATE` offers it. The master sends **only the manifest and its signatures** first.
3. The slave checks them **before it accepts any file data**: updates enabled; the trust statements (see §11); a valid signature by a trusted, non-revoked key; channel, sequence and floor; `min_java`; total size under `update.max_size` (default 256 MiB); free disk space. If a check fails, the slave refuses with a clear reason, and the master shows it.
4. The master sends the files in chunks. The slave writes them only to its single staging slot, `staging/<sequence>/`, checks each file's size and SHA-256, and drops the slot on any mismatch.
5. The slave replies "staged". Nothing changes until it restarts.

At the next start, the launcher checks the staged bundle again, completely, copies it into `versions/<sequence>/`, checks the copy, updates `state.json` and `versions/current` atomically (write, fsync, rename, fsync the directory), and keeps the previous version and the last healthy one.

**Deserialization filter.** PR #736's slave-side `MasterStreamFilter` allows only `AsyncCommand`, `AsyncCommandArgument`, `String` and lists today. Phase 2 adds exactly its new message classes, all final, with only primitive, `String` and `byte[]` fields: `UpdateOffer` (manifest bytes and signatures), `UpdateChunk` (sequence, file index, offset, bytes), and `UpdateRestart`. The filter also gets `byte[]` with a maximum array length equal to the chunk size. Nothing else is added.

**Byte cap per message.** The filter cannot enforce a byte cap on its own: it is called for each object and array, never inside a `String` or a run of block data, so one huge `String` is read in full before the filter sees anything (checked by experiment). The slave therefore puts a **byte-counting stream** **directly** under the `ObjectInputStream`, with any buffering below it (socket, TLS, `BufferedInputStream`, then the counting stream, then the `ObjectInputStream`). A buffer above the counting stream would read ahead and charge bytes of the next message to the current one.
- `readMessage`, the start-of-message mark that `MasterStreamFilter` already uses, resets the count before every top-level `readObject`;
- the counting stream throws an `IOException` as soon as the bytes read since that mark exceed the cap (the chunk size plus 64 KiB for headers and class descriptors), which closes the connection;
- the count lines up with message boundaries: after each top-level `readObject`, it equals the size of the message the master wrote. The `ObjectInputStream` does not read ahead past the end of a message: the byte it peeks to find the next type code is read at the start of the next `readObject`, after the mark, and a `TC_RESET` written between two messages counts toward the next one. This was checked on JDK 21 with `String`s, `ArrayList`s, block data over 1 KiB, `reset()`, and an underlying stream that reports an `available()` of 1 MiB; the tests check it again on JDK 25 (see Test plan).

The filter keeps its class, array length, depth and reference limits, also counted per message from the same mark. `ObjectInputFilter.FilterInfo.streamBytes()` and `references()` are totals for the whole stream, which on the long-lived slave connection only grow, so neither can be compared with a per-message limit directly (the same issue as #736's reference counter).

**Old slaves** answer `Operation Not Supported`, and the master reports "this slave cannot be updated remotely". This is deliberately not a new protocol extension, which would lock every older slave out.

### 6. State, anti-rollback and floor

`state.json`, written atomically, records:
- the **ledger**: one entry per manifest the slave has installed, the installer's included, with its SHA-256, `sequence`, `min_sequence`, the ids of the keys whose signatures verified it, and `launched`, which the launcher sets before it first starts that version (see §4). A `revoke` or `retire` **covers** an entry when it names one of the keys that verified the entry and the entry's `sequence` is in its range: at or above `from_sequence` for `revoke {from_sequence}`, every sequence for `revoke {all}`, above `after_sequence` for `retire`; for a `self` statement, the range is the clamped one the slave stored, never the statement's own (see §11). An entry is **trusted** while at least one of those keys is still trusted for it, that is while no statement that names that key and covers the entry counts against it. A `self` statement counts against every entry it covers. A root statement counts against an entry unless its `keep` list holds the entry's SHA-256. So when several root statements cover the same entry for the same key, the entry stays kept only if **every** one of them lists it; one that does not is enough (Decision 16). This depends only on the set of statements applied, not on their order, so a recompute gives the same result. A kept entry is trusted in every respect: it can run, and it counts for `highest_installed` and the floor. An entry that is no longer trusted stays in the ledger, marked as such, so a later recompute gives the same result. The ledger is capped at 1024 entries; at the cap, the oldest entry is folded into `floor_base` and `highest_base`, two values that a recompute never lowers. At one release a week, the cap lasts about 20 years;
- `highest_installed`: the highest `sequence` among trusted ledger entries and `highest_base`, across all channels;
- `floor`: the highest of `update.min_sequence` from `slave.conf`, `floor_base`, the `min_sequence` of every trusted ledger entry, and the `min_sequence` of every root-signed revocation applied (see §11);
- the genesis anchor, the root key, the release keys and their state, the trust chain applied so far, and the `self` statements with their stored ranges, kept in `config/release-keys.json` (see §11);
- the bad list, by manifest SHA-256 and sequence, **capped at 64 entries**. Entries below the floor are pruned first, since those bundles can never run; then the oldest. If a recompute lowers the floor, a pruned bundle can run again; a bad one is caught again by the trial (see §8).

Rules:
- **Fail closed:** if `state.json` is missing or corrupt while versions exist, the launcher refuses to start and asks for the operator.
- **Only rising, in normal use:** installing a bundle adds it to the ledger, which can only raise `floor` and `highest_installed`. Nothing a master sends can lower them.
- **Recompute after a revocation:** when the slave applies a root-signed `revoke` or `retire` that makes a ledger entry untrusted, it recomputes `floor` and `highest_installed` from the definitions above. This removes what the revoked bundles raised, and nothing else. The launcher logs at ERROR the entries dropped and the old and new values, and the slave reports them to the master. This is how a slave recovers from a stolen release key that pushed the floor above every legitimate release, **as long as it never started one of the thief's bundles**: once the root key revokes the range, with a keep list that names the legitimate releases in it, legitimate versions are trusted and above the floor again, including those the slave started.
- **Recompute at every start:** `floor` and `highest_installed` are derived values. The launcher recomputes them at every start from the ledger, `floor_base`, `highest_base`, `update.min_sequence` and the trust state in `config/release-keys.json`, and writes the result to `state.json`. The slave writes `release-keys.json` first and `state.json` second, so a crash between the two leaves a trust state that the next start turns into the same values as if both had been written.
- **A slave that started an untrusted bundle must be reinstalled:** if the recompute leaves an entry untrusted whose `launched` is set, that slave ran code signed by a revoked or retired key that the root key did not vouch for, as its own account, which could have changed the launcher, `state.json` and `release-keys.json` (see Threat model). An entry on the keep list of every root statement that covers it is still trusted, so the legitimate releases a slave ran in a revoked range never trigger this; only started entries off a list do, such as the thief's bundles. A root revocation without a keep list, or one that leaves out a release a slave started, therefore makes that slave refuse to start, and so does a later, wider root statement that does not repeat the keep list of an earlier one (see §11, The keep list); the release managers issue one only for a range in which no release can be vouched for (see §11). The launcher refuses to start, logs at ERROR the entries concerned and says to reinstall with a current installer. A reinstall here is a fresh install with a new enrolment token: a new launcher, `slave.conf`, `config/` and state, and a new TLS key, since the old private key was readable by the thief's code; only the data roots are kept, and the operator replaces the slave's pinned fingerprint on the master. `--existing` is not enough, since it keeps `slave.conf` and the TLS key. This check is only a hint: the thief's code could have cleared `launched`. The operator goes by the master's audit trail (see §10), which records which slaves started which bundle, and reinstalls every slave it lists for a revoked range; if the master itself may be compromised, every slave that may have received the thief's bundles.
- **Why a recompute cannot be abused:** a `self` statement never covers a sequence at or below `highest_installed` at the time it is first applied, and the slave stores that clamped range, not the one in the statement (see §11). It is never re-clamped against a later, lower `highest_installed`, so it never makes a ledger entry untrusted, even after a root revocation lowered `highest_installed`. Only the root key can, and a root-key holder already decides which keys are trusted. A recompute never goes below what the trusted entries, `floor_base`, `update.min_sequence` and the root's own `min_sequence` justify. It never raises `highest_installed`; it raises `floor` only when a root revocation carries a `min_sequence` above the current floor, which is what that `min_sequence` is for.
- **No trusted entry left:** when every ledger entry is untrusted, the floor is the highest of `update.min_sequence`, `floor_base` and the `min_sequence` of the root-signed revocations; `highest_installed` is `highest_base`, or 0. A root revocation of `all` should therefore carry the last legitimate `min_sequence`, which the release managers know, and its keep list; a slave that installed a kept release keeps it as a trusted entry and does not reach this case. A slave that does, and started one of those entries, is reinstalled (above). Otherwise every installed version is in a revoked range, so the launcher refuses to start (see §4) until a bundle signed by a trusted key is installed, and that bundle is checked against the recomputed floor and the jump limit below.
- **Channel switch:** the sequence is one counter across channels, so switching `update.channel` (for example from `5.0` to `5.1`) only accepts bundles with a sequence higher than `highest_installed`. Going back to an older channel is a downgrade and needs the local steps in §7.
- **Jump limit:** one install may not raise the sequence by more than `update.max_sequence_jump` (default 1000), measured from the higher of `highest_installed` and `floor`. So after a recompute that left no trusted entry and `highest_installed` at 0, the next legitimate bundle is measured from the floor, not from 0. Recovering from a bad jump that no root revocation covers is the local `reset-sequence` (see §7).
- **Old releases:** past `warn_after` of the running version, the slave WARNs at every start and daily, and reports it to the master, which shows it in `SITE SLAVES` and on the sitebot. This makes a master that withholds updates visible without letting a wrong clock stop a slave.

### 7. Downgrades and local recovery

Neither the master nor anyone holding only a valid old signature can make a slave go back to a lower sequence: sequences and floors are signed and kept on the slave. Only a root-signed revocation lowers the floor, and only to what still-trusted bundles justify (see §6); on the slave itself, the operator can also lower it with the commands below.

On the slave, the operator can run `launcher rollback`, to the previous installed version at or above the floor, or `launcher clear-bad <sequence>`. Going below the floor needs `update.min_sequence` lowered in `slave.conf` **and** `--below-floor`.

`launcher reset-sequence <n>` is for a `highest_installed` or a floor that is too high and that no root revocation will bring down: a bad jump by a key that is still trusted, or values folded into `floor_base` and `highest_base` at the ledger cap. With the slave stopped, it:
- deletes every installed version whose sequence is above `n`, and the staging slot;
- clears the ledger and rebuilds it from the installed versions that remain and are still trusted (see §6, keep lists included), keeping their `launched` marks;
- sets `highest_base` to `n` and `floor_base` to 0, so the floor comes again from the remaining entries, `update.min_sequence` and the root revocations' `min_sequence`, which it does not change;
- drops the bad list entries above `n`.

It logs at ERROR the old and new values, and the slave reports them to the master at the next connection. The next bundle must have a sequence above `n`, and the jump limit is measured from the higher of `n` and the floor. It is not a way back from code a thief ran: such a slave is reinstalled (see §6).

### 8. Trial and automatic rollback

A new version is on trial until it has **started cleanly**: the JVM is up, its configuration is loaded, and it has reached the point where it contacts the master, which writes `status/started-<sequence>`.

| What happens | Result |
|---|---|
| The child exits or crashes before `started-<sequence>` | The launcher marks the bundle bad, switches back to the last healthy version at or above the floor, and reports the failure at the next connection. |
| The master is unreachable, refuses the handshake, or restarts the slave during the trial | **Not** a reason to roll back, so a master cannot get a good release marked bad. The slave keeps retrying. |
| The slave stays connected for `update.trial_seconds` (default 300) | The version is recorded as healthy. |

### 8a. Automatic updates (default)

With `update.policy=auto` (the default, Decision 2):
1. **Master first.** The master offers a bundle only once it runs the same version itself.
2. **Rolling, a few slaves at a time** (`update.parallel`, default 1): stage, **drain** (no new transfers; running ones may finish, up to `update.drain_seconds`, default 600), restart, and wait for the slave to come back healthy with the new version (#736).
3. **The rollout stops by itself** when a slave rolls back, and the master logs and announces which slave failed and why.
4. **An update window** (`update.window`, for example `03:00-06:00`) restricts when steps may start.

With `manual`, a bundle is staged but the restart waits for `SITE SLAVE <name> RESTART` or `SITE UPDATE SLAVES`.

### 9. Turning verification off

For development only: `update.signature_verification=disabled-insecure` in `slave.conf`. With it, the launcher logs at ERROR at every start and every install, the slave reports it to the master, and `SITE SLAVES` marks the slave `UNVERIFIED`. The installer cannot set it, and no command from the master can.

### 10. Audit trail

Every step is logged on both sides with the manifest's SHA-256, the sequence and version, the key id that signed it, and the result: offered, refused (with the reason), staged, installed, started, healthy, rolled back, or marked bad. In what slaves send, the master replaces every character outside `[A-Za-z0-9 ._+()-]` with `?` and cuts it to 64 characters, as #736 already does for version strings.

### 11. Release keys: signing, rotation and revocation

- **Algorithm:** Ed25519, in the JDK since 15, so no third-party crypto. Keys are made and signatures produced with stock OpenSSL on an offline machine. This was checked with OpenSSL 4.1 and JDK 25: the JDK verifies these signatures, and a single changed byte fails.

  ```
  openssl genpkey -algorithm ed25519 -out release.key
  openssl pkeyutl -sign -inkey release.key -rawin -in manifest.json -out sig.<keyid>
  openssl pkey -in release.key -pubout -outform DER | tail -c 32 | base64
  ```
- **Who holds it:** official releases are signed by the project's release key, kept offline and never on a master or a build server. A site that builds its own DrFTPD uses its own release key, the same way.
- **The root key:** a separate Ed25519 key that signs **only trust statements**, never a bundle. It is kept offline, off every master and build machine and off the machine used for routine release signing, for example on two encrypted copies of removable media. It is used only when a release key is added, retired or revoked, or when the root key itself is replaced. The project has its own root key; a site that builds its own DrFTPD creates its own. A slave learns the root public key only from the installer: the first root key, and the chain from it.
- **What is signed:** the exact bytes of `manifest.json`, so no canonical JSON is needed. A signature counts once per distinct trusted public key that verifies it; `<keyid>` (the first 16 hex digits of the key's SHA-256) is only a lookup hint. Keys that do not decode, are not canonical or are of small order are refused at load.
- **Where the public keys live:** `config/release-keys.json`, written by the installer and updated only by verified trust statements. It keeps the genesis anchor and the first root public key the installer shipped, the trust chain applied so far (statements and signatures, so the slave can match them by hash), the `self` statements applied, each with the range it was clamped to when applied, and the resulting key set. The launcher refuses to start if the genesis anchor in it differs from its own.
- **Trust statements:** a statement is a small JSON object, carried as the base64 of its exact bytes, so no canonical JSON is needed, with its signatures. The operations, and who must sign them:

  | Statement | Signed by |
  |---|---|
  | `add {key: K}` | the root key **and** K, proving K's holder made it |
  | `retire {key: K, after_sequence: N}`, with an optional `keep` when signed by the root key (see The keep list) | the root key, or K itself |
  | `revoke {key: K, from_sequence: N}` or `revoke {key: K, all}`, with an optional `min_sequence` (see §6) and `keep` when signed by the root key | the root key, or K itself |
  | `root {key: R2}` | the current root key **and** R2 |

- **The trust chain:** every statement signed by a root key is part of one ordered chain. Its signed bytes hold its position `n` (from 1) and `prev`: the SHA-256 of the previous statement's bytes, or, for the first, the genesis anchor. So nobody can reorder the chain, insert into it, or branch from an earlier point without a root signature. Every bundle carries the **whole chain** in `trust.chain`; the installer and `docs/release-keys/` carry it too. The chain only grows when the root key is used, so it stays small.
- **The genesis anchor:** the SHA-256 of the **first** root public key, fixed for the life of the project. It is published in `docs/release-keys/genesis` and the README, and the build writes it into the launcher jar as a constant; a site with its own root key puts its own value there before it builds. It never changes on a root rotation: after `root {R2}`, installers still ship the first root public key R1 and the whole chain from statement 1, which ends with R2 as the root key. The installer checks its own chain against the anchor before it changes anything (see §1a): the R1 it ships must hash to the anchor, statement 1 must have `prev` equal to it, and every statement must verify against the key set at its point; the root and release keys it installs are the ones the chain yields, never keys shipped beside it. So an installer built after any number of rotations bootstraps a slave into the same chain as one installed before them. Only a reinstall with a new root, after the root key was stolen, changes the anchor (see Losing the root key).
- **How a slave reads the chain:** it walks it in order. A statement whose hash matches the one the slave applied at the same position is **skipped**. A chain that is a **strict prefix** of the applied one (an older bundle, or an installer built before the last root statement) is accepted and changes nothing. Otherwise, the first statement the slave has not applied must have `prev` equal to the hash of the slave's last applied statement. From there, each statement is checked against the key set **at its point in the chain**, that is after every statement before it, and applied. So a statement signed by R1 before `root {R2}` stays valid in every later bundle, and one signed by R1 after it is refused.
- **Root statements and `self` statements:** a statement with a valid signature by the root key trusted at its point in the chain is a **root statement**, whatever other signatures it carries: a `revoke {K1, all}` signed by the root key and by K1 is a root statement, in the chain, with its `keep` and `min_sequence` honoured and its range never clamped. A **`self` statement** is a `retire` or `revoke` whose only valid signature is by K, the key it names. A statement carried in `trust.self` that also verifies against a root key, current or replaced, or against a release key other than K, is refused, and so is one in `trust.chain` without a valid root signature at its point (see What a slave refuses).
- **`self` statements:** a `self` statement is not part of the chain, since a thief holding that key could otherwise branch the chain and make it diverge on different slaves. Bundles carry these in `trust.self`. Each is checked on its own signature, applied in any order, and skipped if its hash was already applied. The slave stores the range as clamped when it applied the statement (see below), and re-checks entries against that stored range, never against the statement's own `from_sequence` or `after_sequence`.
- **When statements apply:** a statement is valid on its own signatures, whatever key signed the bundle that carries it. The slave checks the chain and every `self` statement **before** it checks the bundle's own signature; if all are valid, it applies them, even if the bundle is then refused for another reason, recomputes the floor if a ledger entry became untrusted (see §6), and checks the bundle against the resulting key set and floor. So one bundle can carry "add K2" and "revoke K1", both signed by the root key, and be signed by K2 alone.
- **What a slave refuses:** a statement without the signatures in the table, for example an `add` or a revocation of another key signed only by a release key; a statement in `trust.self` that is not a `self` statement as defined above, for example one that also carries a valid root signature; a `keep` list in a `self` statement, or one with more than 1024 hashes, a duplicate, or a value that is not 64 lowercase hex digits; a chain statement signed by a key that is not trusted at its point in the chain, such as a root key already replaced; a chain that differs from the slave's applied chain at a position the slave has applied, has a broken `prev` link, or leaves a gap. A chain shorter than the applied one is not a fault if it matches it statement for statement. One such fault makes the slave refuse the **whole bundle**, with the reason in its report to the master; the master runs the same check when the bundle is put in `updates/`, so the mistake shows there first. The rules are also monotonic: a key that was retired or revoked is never trusted again, and an `add` for it is refused. Replaying an old statement therefore changes nothing: it is skipped by hash.
- **Limits on a key acting on itself:** a `self` statement by K never affects a sequence at or below the slave's `highest_installed` when it is applied: the slave raises `from_sequence` to `highest_installed + 1`, or `after_sequence` to `highest_installed`, and stores that clamped range in `config/release-keys.json`. A later root revocation can lower `highest_installed`, but the stored range does not move with it, so a thief's `revoke {K1, from_sequence: 1}` applied when `highest_installed` was 2100 still starts at 2101 after the recompute, and the legitimate entries up to 100 stay trusted. So a thief holding K can stop K's future bundles but cannot stop installed versions from running, and cannot lower the floor (see §6). Only the root key can revoke an installed range or `all`.
- **Rotation, with an overlap window:**
  1. A bundle carries `add {key: K2}`, signed by the root key and K2. Slaves that install it trust both K1 and K2.
  2. During the overlap, bundles are signed by **both** K1 and K2, so slaves that missed step 1 still accept them, and the `add` reaches them in every later bundle, since each carries the whole chain.
  3. A later bundle carries `retire {key: K1, after_sequence: N}`, signed by K1 or the root key. Slaves then refuse K1-only signatures on sequences above N. Retiring by sequence, not date, keeps clocks out of it.
  4. New installers carry the chain with the `add` and the `retire`, so they install K2, and K1 for sequences up to N.
- **Revocation:** a stolen key is listed in a `revoke` statement signed by the root key, carried in later bundles, in every installer, and in `docs/release-keys/` in the repository. A slave then refuses new bundles signed only by that key, and refuses to run installed versions in the revoked range, falling back to the highest version that is still trusted. It also recomputes `floor` and `highest_installed` without the revoked bundles (see §6), so a floor the thief pushed up comes back down to what legitimate releases set. The revocation's keep list names the legitimate releases in the revoked range, so they stay trusted (see The keep list). That recovers a slave that never started one of the thief's bundles, even if it ran legitimate releases in the range; one that did start one ran the thief's code and must be reinstalled (see §6). The thief cannot sign a revocation of another key or an `add` of its own key, so it cannot take over the trust list or keep the slaves from learning of the revocation. A master can still withhold the bundles that carry it; the revocation then reaches its slaves through the next installer.
- **The keep list:** a root-signed `revoke` or `retire` can carry `keep`, a sorted list of the SHA-256s of `manifest.json` that the root key vouches for: the project's own releases signed by that key in the range the statement covers. It is part of the statement's signed bytes, so nobody can add to it without the root key, and a `self` statement cannot carry one. The statement does not count against a ledger entry or a manifest whose SHA-256 is on it (see §6); when several root statements cover the manifest, each must list it. A manifest kept by all of them stays trusted for the recompute, for the launcher's check at start, and for the `launched` check, as if its key were not revoked for it. The list does not replace a signature: a kept manifest must still carry a valid signature by the key the statement names. A hash on it that the slave never installed changes nothing: it adds no ledger entry and does not move the floor or `highest_installed`. It holds at most 1024 hashes, the ledger's cap, and `tools/sign-trust-statement` refuses to sign a longer one; the chain travels in every manifest, under its 1 MiB limit, and a full list takes about 90 KiB once base64-encoded, which is fine for a statement used this rarely. The release managers build it with `tools/sign-trust-statement` from the release records in `docs/release-keys/releases/` (see §1b): the records of releases signed by that key in the covered range, each checked against the release page and its signed tag, and a record that does not match both is left out. The thief's bundles have no release record, so they are never on it. A revocation without `keep` is allowed, for a range in which no release can be vouched for; every slave that started a release in that range then refuses to start and is reinstalled (see §6).
- **Several root statements over one range:** a manifest stays kept only if every root statement that covers it lists it (see §6 and Decision 16). So a later root `revoke` or `retire` whose range overlaps an earlier one's must repeat the hashes the earlier one kept in that overlap: after `revoke {K1, from_sequence: 50, keep: [A, B]}`, a wider `revoke {K1, all}` must carry A and B in its own `keep`, or every slave that started A or B refuses to start and is reinstalled. `tools/sign-trust-statement` builds the new list from the release records, so it includes them; it also reads the chain in `docs/release-keys/`, and refuses to sign a root `revoke` or `retire` that covers a hash kept by an earlier root statement for the same key without keeping it, naming each such hash, unless the release manager passes `--drop-kept <hash>` for it, for a release later found to be bad. Dropping a kept hash is therefore always a deliberate act by the root key's holder, never a side effect of a wider revocation. The order of the statements in the chain does not change the result, so a slave that receives both in one bundle, one that receives them in two, and a recompute at start all agree.
- **When a slave's only trusted key is revoked:** the same bundle can carry the root key's `add` of a new key, and the revocation's keep list keeps the legitimate releases the slave ran trusted, so the slave recovers by itself, with no reinstall, as soon as its master offers such a bundle. If its installed version is in the revoked range, off the keep list, and no such bundle has arrived, it refuses to start with an error that says to reinstall with a current installer or `launcher install` a current bundle; otherwise it keeps running and logs an ERROR at every start.
- **Replacing the root key:** a `root {key: R2}` statement signed by the current root key R1 and by R2. Once a slave applies it, R1 is no longer trusted for anything new: statements after it in the chain must be signed by R2. The statements R1 signed before it stay in the chain and stay valid at their point, so bundles keep carrying them and slaves skip them by hash. New installers ship the first root public key R1 and the whole chain, and the slave ends up with R2 as its root key (see The genesis anchor).
- **Losing the root key:** if it is destroyed, slaves keep running and updating with the current release keys, but no key can be added or revoked by the root key any more; the site plans a reinstall before a release key must change. If it is **stolen**, the thief decides which release keys are trusted, and nothing signed can tell a slave to distrust its own root key. Recovery is a reinstall of every slave with a new installer that carries a new root key, and so a new genesis anchor and a new chain (`--existing <dir> --replace-root`, see Upgrade / compatibility). That replaces the slave's applied chain **and** its ledger: a slave that kept its old chain would refuse every new bundle at position 1, since the new chain's statement 1 has another `prev`. This is why the root key is used rarely and kept offline.

### 12. Supply chain and provenance

- **Dependencies:** the manifest lists the SHA-256 of every `lib/*.jar`, so the signature covers dependencies, not only DrFTPD's own jars. The release build checks each dependency against a checksum list committed in the repository and fails on a mismatch.
- **Reproducible builds:** a goal. The build sets `project.build.outputTimestamp` and sorted zip entries, so anyone can rebuild a tag and compare the jars' SHA-256 with the signed manifest.
- **Provenance:** releases are built by CI from a signed tag. The build provenance (tag, commit, builder, dependency list) is published on the release page and linked from the manifest's `provenance` field. The release key signs only after the published provenance was checked.

### 13. Renewing the master's and the slaves' certificates

- **Expiry:** the master and the slaves log a WARN from 30 days before the master's or the slave's own certificate expires, and `SITE SLAVES` shows it. An expired but **pinned** certificate is still accepted, with an ERROR at every connection: pinning already identifies the exact key, and refusing would take every slave down with no remote fix.
- **New master certificate, without a manual step:** the operator runs `SITE CERT NEXT <file>` with the master's next certificate. The master sends it to each connected slave over the current verified link. The slave stores it as `config/master.next.pem` and then accepts **either** pin. Once the master switches and a slave has connected with the new certificate, the slave promotes it to `master.pem` and drops the old one after `update.pin_overlap_days` (default 7). Slaves offline for the whole window need a new profile.
- **New slave certificate:** the slave generates a new key, sends the new certificate over its current pinned link, and the master pins both until the slave connects with the new one.
- **The site profile** is rebuilt with the new master certificate, so new installs pin it directly.

### 14. What the master can and cannot do

| | |
|---|---|
| Choose which signed bundle slaves run, among those of their channel above their floor | Yes |
| Get an unsigned bundle, or one signed by an unknown or revoked key, installed | No |
| Replay an old bundle, or send old code under a new sequence | No (sequences are signed) |
| Get a good release marked bad | No |
| Change installed files after the install | No |
| Add, retire or revoke a release key, or replace the root key | No (trust statements need the root key, or the key itself for `retire` and `revoke`) |
| Withhold a trust statement | Yes, as it can withhold updates; installers and the repository carry it too |
| Send JVM options outside the allowlist | No |
| Withhold updates | Yes, but past `warn_after` slaves WARN and report it |
| Turn verification off on a slave | No |

## Configuration

With the installer, **nothing is configured by hand**. The keys below exist for manual installs (phase 1) and to check the installer's result.

`slave.conf`:

```
# Remote updates (RFC 0010). Needs master.ssl.verification_mode=certificate,
# the slave's own TLS key, and config/release-keys.json.
update.enabled=true
#update.channel=5.0
# Lowest sequence accepted (raise after known-bad releases).
#update.min_sequence=0
#update.max_sequence_jump=1000
#update.max_size=256M
#update.trial_seconds=300
#update.pin_overlap_days=7
# Development only: logged at ERROR at every start (section 9).
#update.signature_verification=disabled-insecure
```

`master.conf`:

```
#update.dir=updates
# auto (default): install on every slave once offered, one rolling step at a time.
# manual: stage only; the restart waits for an operator.
#update.policy=auto
#update.parallel=1
#update.drain_seconds=600
#update.window=03:00-06:00
# Allowlisted JVM options sent to slaves (section 4).
#update.slave_jvm_options=-Xmx2g
```

## Upgrade / compatibility

- **Sites that do not use it:** nothing changes. `slave.sh` still starts `Slave` directly.
- **Older slaves** keep connecting; the master says they cannot be updated.
- **Moving an existing slave to the launcher** (once per slave, as its own user): check and run the release installer with `--existing <dir>`, which keeps the roots and `slave.conf`, generates a new TLS key if the slave uses the master's, and writes `master.pem` and `release-keys.json`. The operator then pins the new fingerprint on the master.
- **Running the installer again on a launcher slave** (`--existing <dir>`, for example to update the launcher): the installer's chain is read like a bundle's against the slave's applied chain (it extends it, or is a prefix of it), and its bundle is installed like any other, against the slave's ledger and floor. If the installer's genesis anchor differs from the slave's, it stops, unless `--replace-root` is given.
- **After a stolen root key** (`--existing <dir> --replace-root`): the installer carries a new root key, so a new genesis anchor and a new chain. It installs its own launcher, which carries the new anchor, replaces `config/release-keys.json` with its own, and replaces the ledger with one entry, its own bundle, which seeds `highest_installed` and the floor as on a new box; `floor_base`, `highest_base` and the bad list are cleared, and every installed version is deleted, since none of them verifies under the new root. It keeps the roots, `slave.conf` (including `update.min_sequence`, with a WARN if it is above the bundle's sequence) and the slave's TLS key, and logs at ERROR what it replaced. Keeping the old chain or the old ledger would refuse every new bundle, at position 1 of the chain or below the old floor. A slave that started a bundle signed by a key the thief added is not moved this way: it is reinstalled fresh (see §6).
- **Plugins** are jars in the bundle like any other. A site's own plugins must be in a bundle signed by a key the slaves trust, so a site with its own plugins signs with its own release key.
- **Java** is not updated. With `min_java`, a slave refuses a bundle its JVM cannot run.

## Security considerations

- **What a slave runs:** only jars whose bytes match a manifest signed by a trusted, non-revoked release key, or by a revoked or retired one when every root statement that covers that manifest names it in its keep list, checked by a launcher this mechanism cannot update, at every start.
- **A compromised master** cannot install code, roll back, mark a good release bad, change trusted keys, or pass JVM options outside the allowlist. It can withhold updates (visible through `warn_after`) and still do everything it can already tell a slave to do about files; hardening that connection is a prerequisite for phase 2.
- **Trust changes:** adding a release key or replacing the root key needs the offline root key; retiring or revoking a key needs the root key or that key itself, and a `self` statement, signed only by the key it names, cannot touch installed versions. A stolen release key therefore cannot revoke the others, add its own key, or hide its own revocation. It can raise the floor until it is revoked; the root revocation, whose keep list names the legitimate releases in its range, then makes the slave recompute the floor from the bundles still trusted, so a slave that never started the thief's bundles needs no manual recovery, even if it ran legitimate releases in the revoked range. A slave that started one ran the thief's code and is reinstalled.
- **Trust chain:** statements signed by a root key form one linked chain from a fixed genesis anchor, each checked against the keys trusted at its point, so a root rotation does not invalidate earlier statements, a replaced root key cannot add new ones, and an installer built after a rotation bootstraps into the same chain.
- **The TLS link:** each slave has its own key, so a stolen slave lets an attacker pose as that one slave, never as the master.
- **Enrolment tokens:** single use, short-lived, bound to a name, never in env or argv, with pending enrolments visible on the master. A token stolen before use still lets a rogue host join as that slave until the operator notices.
- **The installer:** checked against a checksum and signature published separately from it, and built from a signed tag.
- **One account:** permission checks and the child's clean environment are hygiene. A compromised slave process is out of scope.
- **Resource use:** size and free space are checked before data is accepted; one staging slot; staged files are copied and checked before use; the bad list and the ledger are capped; a byte-counting stream directly under the `ObjectInputStream` caps every message, including one huge `String`.
- **A compromised slave** gains nothing from this feature: update data flows only from the master to the slaves.
- **Not covered:** a compromised slave process, local root, a release key stolen before it is revoked (a slave that started the thief's bundles is reinstalled), a stolen root key (recovery is a reinstall), and a slave run outside the launcher.

## Alternatives considered

- **Bring URLBootStrap back as it was.** Plain HTTP, no checks: anyone on the path runs code on every slave.
- **Trust the master for code, signatures optional** (the previous revision). Simpler for self-hosted sites, but a compromised master would run code on every slave. Mandatory signatures remove that, and make `update.policy=auto` acceptable.
- **The master signs bundles.** Its key would be on the master, so a compromised master signs whatever it wants.
- **Two accounts, with a root-run install step** (the previous revision). Protects installed code from the slave process, but needs root for setup and a system unit. Dropped by Decision 1.
- **Any trusted release key may change trust** (the previous revision). No root key to keep, but whoever steals one release key can revoke the others, add its own, and keep slaves from learning that its key was revoked.
- **k of n release keys for trust changes, instead of one root key.** No single key to guard, but it needs several independent keyholders, which the project does not have today. The statement format allows it later: a statement would need k valid signatures from the listed keys instead of one root signature (see Open questions).
- **JAR signing (`jarsigner`).** Signs jar entries, not the set of jars, and has no anti-rollback.
- **Full TUF.** The right model, but a large dependency with four roles. This RFC borrows its offline keys, rotation by cross-signing, and freshness warnings.
- **OS packages or Docker images.** Fine for sites that use them; many slaves run on plain boxes, Windows, or accounts without root.
- **Update the launcher through the same channel.** The checking code would become replaceable by what it checks.

## Test plan

**Unit tests (launcher and slave)**
- Manifest: unknown fields ignored; missing or duplicate fields refused; over 1 MiB refused.
- Signatures: unsigned, bad, truncated, unknown key, revoked key (by range and `all`), retired key after `after_sequence`, the same key twice counted once, all-zero and small-order keys refused; rotation with K1 then K1+K2 then K2 only.
- Trust statements: an `add` or a revocation of another key signed only by a release key refuses the whole bundle; an `add` without the new key's signature is refused; a self-signed `revoke` does not stop installed versions; a root-signed `revoke all` does; a revoked or retired key cannot be added again; a replayed statement changes nothing; a bundle signed only by a key added in the same bundle is accepted; the root key alone cannot sign a bundle; a `keep` list in a `self` statement, with more than 1024 hashes, with a duplicate or with a malformed hash refuses the whole bundle, and a keep list changed after signing fails the root signature.
- Trust chain across a root rotation: a slave that applied `[add K1 (R1)]` gets a bundle carrying `[add K1 (R1), add K2 (R1), root R2 (R1+R2), revoke K1 (R2)]`; it skips the first statement by hash, applies the other three in order, and trusts K2 only; a later bundle carrying the same chain plus one R2 statement installs, skipping the first four. A chain statement signed by R1 after `root R2` refuses the whole bundle. A chain with a statement swapped at an applied position, a broken `prev`, or a gap refuses the whole bundle. A chain that is a strict prefix of the applied one (the first two statements only) is accepted, changes nothing, and the bundle is then checked as usual; a prefix with one statement changed is refused. A chain whose statement 1 has a `prev` other than the genesis anchor is refused. A `self` revoke is applied in any order and skipped when replayed.
- Installer after a root rotation: an installer built after `root R2` ships R1 and the whole chain; it checks the chain from the genesis anchor, installs R2 as the root key and the release keys the chain yields, and the slave then accepts the same bundles as a slave installed before the rotation. An installer whose R1 does not hash to the anchor, or whose chain does not verify from it, stops before changing anything. A `release-keys.json` whose genesis anchor differs from the launcher's makes the launcher refuse to start.
- Floor recompute after a revocation: legitimate bundles signed by K1 up to sequence 100 (`min_sequence` 90); a thief with K1 gets bundles at sequences 1100 and 2100 (`min_sequence` equal to the sequence), within the jump limit, installed with `launcher install` and never started; a bundle at sequence 101 carrying the root's `revoke {K1, from_sequence: 101}` and `add K2`, signed by K2, brings `floor` back to 90 and `highest_installed` back to 100, then installs and runs. If that bundle is refused for another reason after its statements are applied, and version 100 is still installed, the launcher runs version 100 at the next start. A `self` revoke by K1 does not lower anything. A thief's `self` `revoke {K1, from_sequence: 1}`, applied while `highest_installed` is 2100, is stored as starting at 2101; after the root revocation brings `highest_installed` down to 100, the entries up to 100 stay trusted, at the next start too. The same thief bundles, with `launched` set on the one at 2100, make the launcher refuse to start after the root revocation, with an error that says to reinstall.
- Keep list: on a slave that only installed and started legitimate K1 bundles up to sequence 100 (`launched` set on each), a root `revoke {K1, all, min_sequence: 90, keep: [the hashes of those bundles]}` with `add K2` gives floor 90 and `highest_installed` 100, with no refusal; the launcher runs version 100, and a K2 bundle at 101 installs and runs, with no reinstall. The same with the thief's bundles at 1100 and 2100 installed and never started gives the same result; with the one at 2100 started, the launcher refuses to start and says to reinstall. The same revocation without `keep`, on the slave that started version 100, makes the launcher refuse to start with the same error: the documented consequence of a revocation without a keep list. A keep-listed hash the slave never installed adds no ledger entry and changes neither value. A kept manifest whose K1 signature is bad is still refused.
- Several covering root statements: on a slave that installed and started legitimate K1 bundles A (sequence 52) and B (sequence 70), and installed a thief's K1 bundle at 1050 without starting it, the root's `revoke {K1, from_sequence: 50, keep: [A, B]}` keeps A and B trusted and drops the one at 1050, with no refusal; a later root `revoke {K1, all}` without `keep` makes A and B untrusted, and the launcher refuses to start and says to reinstall, the documented consequence. `tools/sign-trust-statement`, asked to sign that second statement, refuses and names A and B; with `--drop-kept` for both, it signs. The same second statement repeating `keep: [A, B]` gives no refusal, and the launcher runs B. Order does not matter: the two statements in the other order in the chain (`revoke {K1, all}` first, then `revoke {K1, from_sequence: 50, keep: [A, B]}`) give the same trusted set, floor and `highest_installed` in both variants; so do both statements in one bundle, the two in two bundles, and a recompute at the next start. A root `retire {K1, after_sequence: 55, keep: [B]}` next to `revoke {K1, from_sequence: 50, keep: [A, B]}` leaves A trusted (only the revoke covers it) and B trusted (both list it); the same `retire` with an empty `keep` makes B untrusted.
- Root and `self` statements: a `revoke {K1, all}` in the chain signed by the root key and by K1 is a root statement: it is not clamped, it revokes installed versions, and its `keep` list is honoured. The same statement carried in `trust.self` refuses the whole bundle, and so does a `self` `revoke` of K1 that also verifies against K2 or a replaced root key. A `revoke` of K1 signed by K1 alone is a `self` statement: it is clamped, and a `keep` list in it refuses the whole bundle.
- No trusted entry left: on a ledger whose entries are all in the revoked range, off the keep list and never started, a root `revoke {K1, all, min_sequence: 90}` gives floor 90 and `highest_installed` 0, raises a floor that was below 90, and the launcher refuses to start until a K2 bundle at or above 90 is installed; a K2 bundle at 1050 passes the jump limit, measured from the floor, and one at 1100 does not. `update.min_sequence` and `floor_base` are never undercut. The ledger folds its oldest entry into `floor_base` and `highest_base` at 1024 entries. The recompute survives a restart and gives the same result twice; a crash after `release-keys.json` is written and before `state.json` is gives the same values at the next start.
- `reset-sequence <n>`: versions above `n` and the staging slot are deleted, the ledger is rebuilt from the remaining trusted versions with their `launched` marks, `highest_base` is `n` and `floor_base` 0, `update.min_sequence` and the root revocations' `min_sequence` still count, and the next bundle is measured from the higher of `n` and the floor.
- Prerequisites: the master's key on the slave, `verification_mode=none`, no trusted key.
- Policy: replay, jump over the limit, below the floor, wrong channel, channel switch with a lower sequence, `min_java`, too big, bad file names (`../x.jar`, `x.sh`, `a/b.jar`, empty, Unicode look-alikes), `Class-Path`.
- Zip: duplicates, symlink entry, extra entry, file longer than declared, zip bomb.
- State: corrupt or missing `state.json` fails closed; crash-safe writes; bad list capped at 64 with pruning order.
- JVM options from the master: each allowlisted form accepted; `-XX:OnError`, `-XX:VMOptionsFile`, `@file`, `-Djava.library.path`, `-Dlog4j.configurationFile`, `-javaagent` refused.
- Deserialization filter: the three update classes accepted, oversized `byte[]` and any other class refused.
- Byte-counting stream, on JDK 25: after each `readObject`, the count equals the size of the message written, for `String`s, lists, block data over 1 KiB and a `reset()` between messages (which counts toward the next one), with an underlying stream that reports a large `available()`; a single `String` larger than the cap, and a long run of block data, are refused by the counting stream before they are read in full, and the connection is closed; many messages each under the cap pass on one long-lived stream, since `readMessage` resets the count. The stream is built with the counting stream directly under the `ObjectInputStream`, and a test fails if a buffering stream is put above it.
- `warn_after` in the past gives a WARN and no refusal.

**Launcher tests (Linux CI, one unprivileged account)**
- Install, then switch `current`; a crash before `started` rolls back and marks bad; a refused handshake during the trial causes no rollback.
- A file changed on disk after install is detected at the next start, and the launcher falls back; with no verified version left, it refuses to start with the expected error.
- Running as root is refused; group- or world-writable paths are refused.
- The token is never read from the environment or argv.
- `--existing` on a launcher slave with the same genesis anchor keeps the ledger and the applied chain; with another anchor, it stops without `--replace-root`, and with it replaces `release-keys.json`, the ledger, the bases, the bad list and the installed versions, after which a bundle signed under the new root installs and one signed under the old root is refused.

**Test bed, JDK 25** (a master and two slaves under the launcher, each as an ordinary user; the bed is restored afterwards)
- A signed bundle installs on both, one at a time, and `SITE SLAVES MORE` shows the new version.
- An unsigned bundle and one signed by an unknown key are refused, with no file written.
- A replayed bundle is refused; a revoked key's bundle is refused.
- A bundle signed by a test "stolen" key, installed with `launcher install` and not started, raises the floor; a bundle with the root's `revoke {all}` of that key, whose keep list names the legitimate bundles signed by it that the slaves ran, brings the floor back, and the slave runs the last legitimate version again, with no reinstall. On the other slave, which started the "stolen" bundle, the launcher refuses to start and says to reinstall; a fresh install with a new token, keeping the data roots, brings it back.
- A rotation bundle adds a key with the root key's signature, and a bundle signed only by the new key installs; a bundle whose `add` is signed only by a release key is refused.
- After a test root rotation, a new slave installed from a post-rotation installer accepts the next bundle like the slaves installed before it; after a test root replacement, `--existing --replace-root` moves a slave to the new root and it accepts the new bundles.
- A bundle whose slave exits at start is rolled back, and the rollout stops; with the master stopped during the trial, the version is kept.
- A new master certificate reaches the slaves through `SITE CERT NEXT`, and they reconnect after the switch.
- A reused enrolment token is refused and shows up in the pending list.
- An old slave is reported as "cannot be updated remotely" and stays connected.

**Review:** an independent review of the launcher and the checking code before the first release, and a private security review of phase 2 before it is enabled anywhere.

## Phases

1. **Launcher, signatures and local install.** `launcher install`, `run`, `rollback`, `clear-bad`, `reset-sequence`, signature and file checks at every start, the root key and release keys with the trust chain from the genesis anchor, rotation and revocation with keep lists, the release records in `docs/release-keys/releases/`, the ledger and the recompute at every start, `tools/make-slave-bundle`, `tools/sign-slave-bundle` and `tools/sign-trust-statement`. Useful on its own: copy a signed bundle over SSH.
2. **Distribution by the master and automatic rolling updates.** Transfer, drain, reports, the deserialization filter additions, the byte-counting stream directly under the `ObjectInputStream`, JVM option allowlist, master certificate renewal. Needs the companion PR. A private security review comes first.
3. **Zero-touch provisioning.** The installer and its published checksums, site profiles, enrolment tokens, pending enrolments, pinning on first join.

Each phase is a separate PR, with tests and a test bed run.

## Open questions

1. **Joining without a token.** Should a profile allow auto-registration by address mask on a private network? More zero-touch, but anyone on that network could join.
2. **Disk discovery.** Should the installer discover data disks and use them as roots, or only use the profile's root pattern?
3. **Signature threshold.** Should official releases need two signatures (2 of N release keys) instead of one? Should trust statements need k of n root keys instead of one root key?
4. **Expired pinned certificates.** Is accepting an expired but pinned master certificate, with an ERROR, the right trade-off, or should it be refused after a grace period?
5. **Windows.** Is a per-user scheduled task good enough to supervise the launcher on Windows from phase 1, or should Windows come later?
