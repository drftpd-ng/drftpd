# RFC 0009: Operations tooling (doctor, management API, event feed, slow transfers, release stats, glftpd migration)

## Summary

- **Status:** Draft
- **Target:** 5.0. The 4.0.x branch is feature-frozen.
- **Addresses:** [#747](https://github.com/drftpd-ng/drftpd/issues/747). Ideas collected while comparing DrFTPD with glftpd and with glftpd-rs, a Rust reimplementation of glftpd (https://git.glftpd.rs/scene/glftpd-rust). Only ideas are taken from glftpd-rs: its repository has no licence file, so no code, text or configuration is copied.
- **Scope:** six independent features for site operators, each shipped in its own small PRs:
  1. `SITE DOCTOR`: a read-only health and configuration check.
  2. A local management API (HTTP/JSON), with Prometheus metrics.
  3. An event feed for external tools, replacing the "exec hooks" idea.
  4. Better slow and stalled transfer handling in the `traffic` plugin.
  5. Per-release statistics (`SITE RELSTATS`).
  6. A glftpd migration checker, then an importer.

  It also records why two glftpd-rs protocol extensions (parallel FXP and directory upload) are deferred.

## Motivation

DrFTPD has most of the features of a glftpd site with its usual scripts: zipscript, nuke and autonuke, requests, pre, dupecheck, sitebot, archive and autofreespace. It also distributes files over slaves. What it lacks is mostly **tooling around the server**:

- There is no single place to see that the configuration is valid and the site is healthy. Recent fixes showed how quietly things fail today:
  - an invalid `master.ip` or `bind.ip` used to listen on every interface (fixed in 4.0.14);
  - `SITE RELOAD` drops an invalid command definition without saying so;
  - an incompatible Lucene index is set aside at startup and only shows in the log.
- External tools (stats pages, monitoring, IRC bots other than the built-in sitebot, scripts) can only use FTP commands or parse log files.
- glftpd sites rely on scripts that react to events (`glftpd.log` lines). DrFTPD has an internal event bus, but nothing leaves the JVM.
- Moving a site from glftpd is a manual job.

## Background: what exists today

| Area | Today |
| --- | --- |
| Configuration checks | Each component reads its file on start or reload. Some invalid values stop startup (4.0.14 for the bind addresses); others are logged at WARN or silently ignored. There is no command that checks everything. |
| Status | `SITE STATUS` (uptime, memory, hardware), `SITE SLAVES`, `SITE SWHO`, `SITE BW`. All need an FTP session, and their text output is for humans. |
| Events | The master publishes events on its event service: `TransferEvent`, `DirectoryFtpEvent` (MKD, RMD, …), `NukeEvent`, `SlaveEvent`, `UserEvent`, `RequestEvent`, `InviteEvent`, `BadFileEvent`, `SlowTransferEvent`, `ReloadEvent` and others. The sitebot subscribes to them for its announces. Nothing exports them. |
| Slow transfers | The `traffic` plugin applies a per-type minimum and maximum speed (by path, perms, direction), and can throttle, kick or ban. Its opt-in `Dual` type detects several simultaneous transfers of the same release. There is no stall detection (a connection that sends nothing), no grace period at the start of a transfer, and no history of kicks. |
| Release statistics | The zipscript and `raceleader` plugins compute race data for the sitebot announces (who uploaded what, at what speed). It is not stored for later queries. |
| glftpd migration | None. |

## 1. SITE DOCTOR

A siteop command that runs read-only checks and prints one line per check, with `OK`, `WARN` or `FAIL`, then a summary.

```
SITE DOCTOR            all checks
SITE DOCTOR config     only the configuration checks
SITE DOCTOR slaves     only the slave checks
```

Phase 1 checks (master side, no change to any state):
- **Configuration files:** every `.conf` file that the master and the loaded plugins read parses. Unknown keys and invalid values are reported with the file, the key and the value. This reuses the parsers, with a "validate only" path that builds the objects without installing them.
- **Command definitions:** every command defined in `config/commands/**` has a loadable class and method, so nothing is dropped silently by `SITE RELOAD`.
- **Network:** the bind addresses resolve (`master.ip`, and `bind.ip` reported by each slave), `pasv_addr` values resolve, and the passive port range is valid.
- **TLS:** the keystore loads; the certificate expires in more than 30 days (WARN below that, FAIL once expired); the master–slave TLS settings are consistent with what the slaves report.
- **Slaves:** every known slave is online, each root exists and is writable, free space is above the `autofreespace` threshold when that plugin is on, and the clock difference to the master is small (WARN above 30 s; transfers and timestamps depend on it).
- **Storage:** userdata and VFS files are readable, there is no left-over temporary file from an interrupted write, and the Lucene index state (open, or set aside as incompatible).

Phase 2: `SITE DOCTOR reload` validates the configuration files on disk **as `SITE RELOAD` would load them**, without applying them. This answers the question "is it safe to reload?", which the current non-atomic reload can't.

Output stays plain text, short enough for IRC (the sitebot can expose it as `!doctor` for siteops).

## 2. Local management API

An HTTP/JSON API for monitoring and for tools, **disabled by default**.

- **Server:** the JDK's built-in `com.sun.net.httpserver`. It adds no dependency and is enough for a small local API.
- **Binding:** `127.0.0.1` by default, with a configured port. Listening on another address needs an explicit setting, and then TLS (the master's keystore).
- **Authentication:**
  - a bearer token, generated on first start into a file readable only by the site user, never logged;
  - read-only and admin scopes, as separate tokens.
- **Phase 1, read-only:**
  - `GET /api/v1/status`: version, uptime, users online, totals;
  - `GET /api/v1/slaves`: online state, free space, transfer counts;
  - `GET /api/v1/sessions`: users online and what they are doing, as in `SITE SWHO`, with IP addresses only for the admin scope;
  - `GET /api/v1/doctor`: the `SITE DOCTOR` result as JSON;
  - `GET /metrics`: Prometheus text format (bytes up and down, transfers, users online, slaves online, free space per slave, event queue sizes).
- **Phase 2, actions (admin scope):** kick a session, reload, put a slave offline. Each action is logged like the matching SITE command, with the token name as the actor.
- **CLI:** none at first. The API is meant to be used with `curl`, and a small `drftpd-admin` script can follow if people want one.

## 3. Event feed (instead of exec hooks)

An opt-in plugin that turns the master's events into **JSON lines** for external tools.

- **Events:** the ones already published, mapped to a small, documented and versioned schema. Each line has `v`, `type` and `time`, then the fields of that type. The first types are:
  - `upload` and `download` (`TransferEvent`);
  - `mkdir` and `rmdir` (`DirectoryFtpEvent`);
  - `nuke` and `unnuke`, `request` and `reqfilled`, `pre`;
  - `slave_online` and `slave_offline`, `login` and `logout`, `badfile`, `slow_transfer`.
- **Outputs**, each one optional:
  - a JSON lines file (rotated like the logs), which scripts can tail;
  - UDP datagrams to configured destinations, optionally authenticated with HMAC-SHA-256 and a shared key. Encryption (AES-GCM) is an open question: these are usually local or VPN links.
  - Phase 2: a `glftpd.log`-compatible output, for scripts written for glftpd (ngBot and others), for the event types that have an equivalent there.
- **Never blocks the server:**
  - events go through a bounded queue, written by one background thread;
  - when the queue is full, events are dropped and counted (the count shows in `SITE DOCTOR` and `/metrics`);
  - a slow or dead receiver can't slow transfers.
- **Privacy:** client IP addresses are left out unless the operator turns them on, and paths can be filtered by section (no private sections in the feed).

### Why not exec hooks

The earlier idea was glftpd-style exec hooks: run a shell script before or after a command, with the script able to refuse the command. Compared with that:

- **After-the-fact uses** (announces, stats, mirroring, notifications) are most of what glftpd scripts do. The feed covers them without running anything inside the server, so there is no process spawning, no shell quoting and no timeout handling in the transfer path.
- **Vetoes** (refusing an upload or a command) need the server to wait for the script. Done in the server, they cost latency on every command and are a frequent source of security holes: injection through file names, and scripts running with the server's rights. DrFTPD already has Java `@CommandHook` PRE hooks for vetoes, used by the zipscript, dupecheck and nukefilter.

So this RFC **drops exec hooks**. If a real need for external vetoes shows up later, a separate RFC can propose a narrow mechanism, for example a local HTTP callback with a strict timeout and a fail-closed or fail-open setting per hook.

## 4. Slow and stalled transfers (traffic plugin)

These are extensions of the existing `traffic` types, all off unless set:
- `x.stalltime`: act when a transfer has moved no bytes for this many seconds, even if its average speed is still above `minspeed`.
- `x.grace`: ignore the first N seconds of a transfer (TCP slow start, TLS handshake, a slave starting to read).
- **Kick history:** a small JSON file (user, release, speed, action, time), and `SITE SLOWKICKS [user]` to read it. It is also sent to the event feed as `slow_transfer`.
- **Later, if wanted:** a threshold relative to the race, for example kick a downloader below 10 % of the median speed of the others on the same release. This needs the per-release data of part 5.

**Phase 1 as implemented:** `x.stalltime` is watched by the master (a scan of the running transfers, with no protocol change). It only counts the time between two reports of a slave which show the same byte count, and uses at least 30 seconds for uploads and 60 for downloads; a slave sends reports while a download waits for the client, so older slaves see stalled uploads only; `x.grace` is passed to the slave, which enforces `x.minspeed`. The kick history is off unless `history.size` is set, and records the name of the type, not whether it acted for speed or for a stall. The event feed is not part of this phase, and neither is the threshold relative to the race.

## 5. Per-release statistics

When a release is complete, or when its last transfer ends, store a short summary in the directory's plugin data:
- the first and last upload times, and the race duration;
- total bytes, file count, and the average and peak speed;
- per user and per group: bytes, files and average speed;
- the slaves used.

`SITE RELSTATS <dir>` prints it, and the management API exposes it. It is computed from the events the zipscript and `raceleader` already see, so the race isn't measured twice. Graphs are out of scope: they can be drawn from the API.

**Phase 1 as implemented:** off unless `relstats.enabled=true`. A STOR post hook of the zipscript records each upload (user, group, size, transfer time, slave) as JSON text in the untyped plugin data of the directory, so that older versions still load it, and `SITE RELSTATS` (siteops by default) sums the records up when asked. With an `.sfv` only its files count, without one every upload does. Uploads made before it was switched on are not known, and there is nothing in the management API yet.

## 6. glftpd migration

- **Phase 1, report only:** `drftpd-glftpd-check <glftpd.conf>`, a standalone tool that changes nothing. It reads the glftpd configuration and the user and group files, and prints for each item whether it maps directly, maps with a change, or has no equivalent:
  - users with their flags, ratio, credits, IP masks and groups;
  - the main `glftpd.conf` keys (sections, `privpath`, `upload`, `download`, `delete` permission lines, `pasv_ports`, …);
  - installed scripts, by name only, with the DrFTPD plugin that replaces them when there is one.
- **Phase 2, import:** create the DrFTPD users and groups, and write a commented permission file to review.
  - **Passwords:** glftpd stores its own salted hashes. Either DrFTPD learns to verify that format (and re-hashes on the next login), or imported users must set a new password. This is an open question.

**Phase 1 and 2 as implemented:** `drftpd-glftpd-check <glftpd.conf> [glftpd directory]` reports and changes nothing. The import is a command of the master, `SITE GLFTPDIMPORT [apply]` (siteops, dry run without `apply`), and only reads `config/glftpd-import/`, so that it cannot be used to read other files. Passwords (open question 5): DrFTPD already verifies the glftpd hash, so it is stored as it is where `passcrypt` is glftpd, bcrypt or argon2; with any other setting the user gets a random password and needs `SITE CHPASS`. Users and groups which exist are left alone, and only groups created by the import get group admins. The permission file is only written for review. Credits of other stat sections, statistics and nuke rules are reported, not imported; accounts with an expiry or time restriction are left out, and so are groups and users whose name a permission of DrFTPD uses, also negated (`!-name` exempts a user from a rule such as `denydownload`).

## Deferred: glftpd-rs protocol extensions

glftpd-rs defines two experimental FTP extensions. Both are advertised in `FEAT`, so standard clients ignore them, and both need a client that implements them. Today that means patched cbftp and lftp builds that ship with glftpd-rs.

- **GLRS-XFER1 (parallel FXP):**
  - One file is copied between two servers over 2 to 8 parallel TLS connections, instead of one. The FXP client asks the source server for an "offer" (`GLRS OFFER <path>`), a token naming the source address, the file size, a certificate fingerprint and a secret. It passes the token to the destination (`GLRS ACCEPT <token> <path>`), then sends `STOR` and `RETR` as usual.
  - The destination opens the N connections. Each one authenticates with an HMAC over the offer and carries a fixed byte range of the file. The client never sees the data.
  - The gain is on long, fast links, where one TCP connection can't fill the bandwidth.
  - In DrFTPD the data would flow between slaves and the other site. The master would ask the slave to open the listener, as for `PASV` after `PRET`, and build the token with the slave's address and certificate.
- **GLRS-SPREAD (directory upload):**
  - `DPUT <dir>` uploads a whole directory over **one** data connection: a JSON manifest (paths and sizes), then each file's bytes, with a JSON result per file. It saves one data connection, one TLS handshake and one `PRET` per file, which counts for releases with many small files.
  - In DrFTPD, all files of one `DPUT` would go to one slave, and the zipscript would run per file as usual.

Both are interesting, but they are experimental, have one server implementation, and depend on client patches that are not upstream. Proposal: don't implement them now. Revisit if:
- the specifications are marked stable;
- the client patches are accepted upstream (cbftp, lftp) or adopted by other clients;
- someone wants interoperability between DrFTPD and glftpd-rs sites.

Contacting the glftpd-rs authors about interoperability would be the first step then.

## Upgrade / compatibility

Everything here is new and off by default, except `SITE DOCTOR`, which only reads. Existing configurations keep working unchanged. The event feed schema and the API are versioned (`v` field, `/api/v1/`), so they can change without breaking tools.

## Security considerations

- **Management API:**
  - local-only by default, disabled by default;
  - tokens in a file readable only by the site user, compared in constant time, never logged;
  - separate read-only and admin scopes;
  - TLS required for anything other than loopback;
  - actions logged like their SITE commands.
- **Event feed:**
  - leaves IP addresses out by default and filters private sections;
  - authenticates UDP datagrams with a key when one is set;
  - never blocks the server.
- **SITE DOCTOR:** siteop only. It must not print secrets (keystore passwords, API tokens, API keys of plugins such as OMDb), only whether they are set.
- **Migration tool:** reads glftpd files, which contain password hashes. It never prints them, and the report says only whether a hash format is supported.

## Test plan

- **SITE DOCTOR:** unit tests per check with broken inputs (invalid key, missing command class, unresolvable address, expired certificate, missing root, clock skew); bed tests with a healthy setup (all OK) and with deliberately broken configs, restored afterwards.
- **API:**
  - requests without a token, with a wrong one and with a read-only one on admin routes are refused;
  - the server binds to loopback only by default;
  - the `/metrics` output parses with the Prometheus text format rules.
- **Event feed:**
  - schema tests per event type;
  - a slow receiver and a full queue drop events and count them, while transfers keep their speed (bed);
  - nothing private leaks with the default settings.
- **Traffic:** stall and grace on the bed (a client that pauses mid-transfer, a slow start); the kick history file survives restarts.
- **Release stats:** a scripted race with two users on two slaves, then `SITE RELSTATS` matches the transfers.
- **Migration:** sample glftpd files (written for the tests, not taken from a real site), compared with the expected report.

## Open questions

1. Which order? Proposed: `SITE DOCTOR` first (smallest and most useful now), then the event feed, the API, traffic, release stats, then migration.
2. Event feed: is HMAC enough for UDP, or do we also want encryption (AES-GCM) for feeds sent over the Internet?
3. Is the `glftpd.log`-compatible output worth maintaining, or is the JSON feed enough?
4. Management API: is the JDK HTTP server acceptable, or is a small embedded server preferred for HTTP/2 and better TLS options?
5. Migration: verify glftpd password hashes in DrFTPD (so users keep their passwords), or require a reset?
6. Do we agree to drop exec hooks in favour of the event feed and Java PRE hooks?
7. GLRS-XFER1 / GLRS-SPREAD: keep them deferred as proposed, or contact the glftpd-rs authors now about interoperability?
