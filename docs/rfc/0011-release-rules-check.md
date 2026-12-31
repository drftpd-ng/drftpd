# RFC: Release rules check

2026-12-18

## Summary

An optional master plugin that checks releases against a rule set written by the site admin, modelled on the scene release rules: the release name when the directory is created, the packaging once the race is complete, and the technical data that mediainfo already extracts from the sample. By default it only reports (metadata, announce, audit log). Refusing a directory or nuking a release are per-rule choices that the admin has to make explicitly.

- **Status:** Draft, for discussion
- **Addresses:** [#746](https://github.com/drftpd-ng/drftpd/issues/746). Related to [RFC 0006](0006-pzs-ng-parity.md) (pzs-ng parity), which covers per-file upload checks
- **Scope:** a new master-only plugin (proposed name `rulescheck`, package `org.drftpd.rulescheck.master`), a rule-file format, three SITE commands, one announcer, and two small additive changes in other plugins (autonuke, mediainfo-common). No slave protocol change. 5.x only.

## Motivation

Scene releases follow published rule documents per category (TV, movies, Bluray, MP3, ...); admins can read the official rules at scenerules.org. They fix things such as tag order in the name, valid source, resolution and codec words, archive splitting, required files, and what the video stream must look like for a given tag.

Sites enforce parts of this with unrelated tools: `nukefilter` regexes, `autonuke` for missing files, zipscript options, IRC bot scripts. None of them knows about "a rule set": no version, no rule id in the nuke reason, no "which rules apply here?" or "would this release pass?", and every check is either silent or a nuke.

This RFC proposes one place to express such rules as data, warn-first, with every report or nuke traceable to "rule set X, version Y, rule Z".

The project ships the file format, the engine and a few small example rules written by us. It does **not** ship copies of the scene rule documents: they are third-party documents, they change, and sites follow different subsets. Admins write their own rule sets.

## Background

What exists today, by area (5.0 branch at the time of writing).

### Name checks at MKD: `nukefilter`

- `NukeFilterPostHook.doMKDPostHook` is a `@CommandHook(commands = "doMKD", priority = 35, type = HookType.POST)`. It only acts on a successful `MKD` (reply 257). Names matching `nuke.exempt.dirnames.regex` are skipped (default: `CDn`, `Sample`, `Subs`, `Proof`, ...).
- Global keys `global.filter.string`, `global.enforce.string`, `global.filter.regex`, `global.enforce.regex`, `global.filter.year`, `global.enforce.year`, `global.filter.group`, `global.enforce.group`, and the same keys per section (`<n>.section`, `<n>.filter.regex`, ...). Lists are `;`-separated, with an optional `~<mult>` nuke multiplier per entry.
- A match does not reject the `MKD`. It schedules a `NukeFilterNukeTask` (`OneShotTimer`, `global.nuke.delay`, default 120 s), which skips `[NUKED]-` and approved directories (`Approve.isApproved(dir)`) and calls `NukeUtils.nuke()` as `nuke.nuker`.
- `nukefilter.conf` is reloaded on `ReloadEvent`. An invalid entry logs a warning and falls back to a default; it never disables the plugin.

So nukefilter has one action (nuke) per pattern. It cannot express "tag A before tag B" or "exactly one resolution word", and it cannot only warn.

### Refusing an MKD: `dupecheck`

`DupeCheckHooks.doDupeCheckMKD` is a `doMKD` **pre** hook. It refuses the command with `request.setAllowed(false)` and a denied response. This is the pattern a name check would use to reject a directory before it exists. `ZipscriptBannedFilenamesPreHook` does the same for `STOR` (reply 553, priority 11).

### Delayed nukes: `autonuke`

- `AutoNukeHook.doMKDPostHook` (`doMKD`, POST) queues new release directories in `DirsToCheck`: those whose parent is the section root, or the date directory of a `DatedSection`.
- `ScanTask` (every 60 s) runs each `Config` over the queue. `NukeTask` re-runs `ConfigChain.simpleConfigCheck(dir)` just before nuking, so a release fixed or approved meanwhile is not nuked. With `debug=true` (shipped default) it only logs.
- Rule types are `Config` subclasses found by reflection (`getSubTypesOf(Config.class)` in `AutoNukeManager.initConfigs()`; type name = class name without `Config`). `autonuke.master.imdb.IMDBConfig` already reads another plugin's directory metadata (`IMDBInfo.IMDBINFO`).
- The nuke reason is fixed per config entry (`x.nuke.reason`, used in `Config.handleDirectory()`); one config cannot give a different reason per release.
- The queues are in memory (`ConcurrentLinkedQueue`) and lost on restart.

### Packaging: `zipscript`

- `ZipscriptPostHook` (`doSTOR`, POST) checks each upload against the SFV and publishes `SFVMemberTransferEvent` with the `SFVStatus`; `SFVAnnouncer` treats `isFinished()` as race complete. Zip releases have `ZipTransferEvent` and `DizStatus`.
- Per-file policies (several from RFC 0006): `banned.filenames[.override.N.*]` (`BannedFilenames`), `nfo.deny.second`, `nfo.deny.zipdir`, `nocheck.dirs` (`ZipscriptStrictness`), and per-section `SECTION.audio.*` genre/year/bitrate rules with `action=warn|delete` (`AudioRules`, `AudioRulesEnforcer`, first audio file only).
- Rejected files are announced via `BadFileEvent` / `BadFileAnnouncer` (type `store.bad`).
- `ReleaseRules` / `ReleaseGuardPreHook` (`downloadinc`, `deletecomplete` path permissions, registered by `ReleaseExtendedPermissions`) find a file's release dir by walking up at most `MAX_LEVELS = 3` directories. Since `ReleaseRules` is taken, this RFC says "rules check".

Nothing looks at a finished release as a whole: volume sizes and counts, number of NFOs, allowed subdirectories.

### Technical data: `mediainfo`

- `MediaInfoPostHook.doSTORPostHook` (`doSTOR`, POST) runs only for extensions listed in `extensions` (shipped **empty**) outside `sections.exclude`.
- `MediaInfoVFSData.getMediaInfo()` has the slave run the `mediainfo` binary and waits (`rslave.fetchResponse`). Post hooks run in `StandardCommandManager.execute()` before the reply is written, so this delays that upload's 226. The result is stored **on the file** (`MediaInfo.MEDIAINFO`) and published as `MediaInfoEvent(mediaInfo, dir)` (`publishAsync`).
- `MediaInfo` keeps mediainfo's text output as one `HashMap<String, String>` per stream (`getGeneralInfo()`, `getVideoInfos()`, `getAudioInfos()`, `getSubInfos()`), keyed by the printed label (`Width`, `Height`, `Format`, `Frame rate`, `Language`, ...). Values are display strings ("1 920 pixels"), not numbers. A truncated file (`getSampleOk()` false) is removed from the VFS.
- One rule exists: `<section>.audio.lang.allowed` (`AudioLanguageRule`) nukes when no audio stream has an allowed language; `AudioLanguageRule.canonical()` maps names and ISO 639 codes.
- In practice mediainfo sees the **sample** (or an unpacked file), never files inside RAR volumes.

### Release names elsewhere

- `TvMazeUtils.isRelease()` uses `(\w+\.){3,}\w+-\w+`. `TvMazeParser` finds `sNNeNN`, `NxNN`, a year and a country with regexes.
- `org.drftpd.imdb.master.search.ReleaseNameParser` (RFC 0002) splits a name into group (text after the last `-`), tokens (on `.`, `_`, spaces), a built-in tag vocabulary (`DEFAULT_TAGS`: resolutions, sources, codecs, editions, languages), year and title. It recognises TV tokens (`TV_TOKEN`) and skips them.

So two tokenizers already exist, each private to its plugin.

### Showing data on directories

Plugins store per-directory metadata with `dir.addPluginMetaData(Key, value)` (`IMDBInfo.IMDBINFO`, `TvMazeInfo.TVMAZEINFO`, `FlacInfo.FLACINFO` on the directory). It is written to the VFS JSON files and shown in listings through `AddListElementsInterface` implementations such as `MediaInfoList` and `ZipscriptList`.

## Proposal

### 1. Rule sets are data

- One file per rule set under `config/plugins/rulescheck/`, extension `.rules`. Each file declares a **name** and a **version** (for example `tv-hd` / `2026-1`). Both appear in every report and nuke reason.
- `rulescheck.conf` lists the active files in order (`ruleset.1=...`, `ruleset.2=...`). Each rule set binds itself to path globs (`bind.N=/TV-HD/*`) using the same glob syntax as `perms.conf` (`GlobPattern`). A release directory is checked against **the first rule set whose binding matches**, in `rulescheck.conf` order. This is the same "first match wins" rule as path permissions, and the order is visible in one file.
- Files are read at plugin start and on `ReloadEvent` (`SITE RELOAD`).
- **A broken file is never loaded.** Any error in a file (unknown key, unknown check type, duplicate key, missing `id`, invalid glob or regex, a value out of range) rejects **that whole file**. The plugin logs a WARN naming `file:line` and the problem. A partial rule set is never loaded, because it would silently pass releases that the admin meant to check. Other rule sets are unaffected.
- **On reload, the last good version stays.** If the new file is rejected, the version that was loaded before keeps running, and the WARN says so; it is replaced once the file is fixed and reloaded. At startup there is no earlier version, so a broken file leaves its set disabled. `SITE RULESET -status` lists for each set the loaded version, whether a newer file was rejected, and its first error.

### 2. Rule file format

Properties style (`key=value`, `#` comments), numbered like `autonuke.conf` (`rule.N.*`), so admins recognise it. Two deliberate differences from `java.util.Properties`, which is why the plugin uses a small line reader of its own:

- it reports the line number of an error and rejects duplicate keys (`Properties` silently keeps the last one);
- values are taken literally, with no backslash escape processing, so a regex is written as `\d` and not `\\d`. The `nukefilter.conf.dist` note "escaping of \ required" is a known trap. There are no continuation lines.

A rule has an `id` (short, unique in the set, used in reasons and overrides), a `check` type from a fixed list implemented in Java, the parameters of that type, an optional `action`, and an optional `message`. There is no scripting and no way to run commands from a rule file.

Vocabularies are declared once per set (`vocab.<class>=word, word, ...`) and used by the name checks. Matching is case-insensitive. Entries may contain separators (`H.264`, `WEB-DL`, `DDP5.1`). The tokenizer tries the longest entry first.

### 3. Check stages

#### Stage 1: name, at MKD and SITE PRE

Only release directories are checked, with the same definition as `AutoNukeHook`: the parent is the section root, or the date directory of a dated section. Subdirectories (`CD1`, `Sample`, ...) are covered by stage 2.

The name is parsed once into a `ParsedName`:

1. **group:** the text after the last `-`, as in `ReleaseNameParser`;
2. **tokens:** split on `.` and `_`;
3. **anchor:** the first episode token (`S01E02`, `S01E02E03`, `S01`, `S2026E12`, a date `2026.12.18`; built-in patterns, the same family as `TvMazeParser`) or year token (19xx/20xx), as chosen by `anchor=episode|year|none`. Tokens before the anchor are the **title** and are never classified, so a show called `The.Web` is not read as a source tag;
4. **classification:** each token after the anchor gets the class of the first vocabulary it matches, or `unknown`.

Name check types:

| Type | Verifies | Parameters |
| --- | --- | --- |
| `name.required` | each listed class occurs at least once | `classes` |
| `name.unique` | each listed class occurs at most once | `classes` |
| `name.order` | classes that are present appear in this relative order | `classes` |
| `name.unknown` | no token after the anchor is unclassified | `allow` (extra words) |
| `name.charset` | only these characters are used | `allowed` (character ranges) |
| `name.length` | length bounds | `min`, `max` |
| `name.group` | group suffix present and shaped | `pattern` |
| `name.regex` | escape hatch: must (or must not) match | `pattern`, `mode=match|reject` |

A bad name is **never refused**. The `MKD` succeeds; a `doMKD` post hook stores and announces the result, and a rule with `action=nuke` nukes it later through autonuke (see 5). A bad name can often be fixed in time (a `DIRFIX`), and a wrong rule must not block a group during a race. Refusing an `MKD` stays the job of `dupecheck`, which refuses dupes as today.

`SITE PRE` moves an existing directory. The post hook re-checks the name with the rule set bound to the destination, because the destination section may have a different set.

#### Stage 2: packaging, after race completion

Triggered by `SFVMemberTransferEvent` when `getSFVStatus().isFinished()` (and `ZipTransferEvent` for zip releases), for the release directory found as in stage 1. It is re-run when another SFV directory of the same release completes (`CD1`, `CD2`). The work only reads the master VFS: names, sizes and subdirectories. It never contacts a slave.

The NFO and sample often arrive after the last volume, so the result is **provisional** at completion and final `pack.settle` minutes later (default 10) or on `SITE RULESCHECK`. Only the final result is announced by default.

| Type | Verifies | Parameters |
| --- | --- | --- |
| `pack.count` | number of files matching a glob | `glob`, `min`, `max` |
| `pack.archive` | archive volumes: count, and all volumes except the last have the same size, which is in an allowed list | `glob`, `sizes` (MiB), `max.volumes` |
| `pack.forbidden` | no file matching these globs | `globs` |
| `pack.subdirs` | only these subdirectory names (glob) | `allowed` |
| `pack.subdir.count` | number of files of a kind inside a named subdirectory | `subdir`, `glob`, `min`, `max` |

These checks do not replace zipscript: CRC, the SFV-first rule, banned names and NFO denial stay upload-time checks in zipscript, which are cheaper and act earlier. The rules check looks at the finished release as a whole.

#### Stage 3: technical, from mediainfo

Triggered by `MediaInfoEvent`. The event already carries the parsed `MediaInfo`, so the rules check never runs mediainfo itself. The release directory is the event's directory, or its parent when that is a sample directory (the same lookup `MediaInfoPostHook` uses for the language nuke). The tags come from the stage 1 `ParsedName` of the release.

| Type | Compares | mediainfo fields used |
| --- | --- | --- |
| `media.resolution` | resolution tag against the frame size; passes if width **or** height matches, so cropped widescreen passes | Video `Width`, `Height` |
| `media.codec` | codec tag against the stream: for example `x264`/`x265` need an encoder library of that name, `H264`/`H265` need `AVC`/`HEVC` | Video `Format`, `Writing library` |
| `media.hdr` | `DV`/`HDR`-type tags against the HDR metadata | Video `HDR format` |
| `media.audio` | `MULTi` against the number of audio streams and distinct languages; a language tag against the stream languages (via `AudioLanguageRule.canonical()`) | Audio `Language`, stream count |
| `media.framerate` | allowed frame rates | Video `Frame rate` |
| `media.bitrate` | video bitrate floor | Video `Bit rate` |
| `media.container` | container format | General `Format` |

**What is missing today**, and what the check does about it:

- **Values are display strings.** They depend on the mediainfo version and build ("1 920 pixels", "23.976 (24000/1001) FPS", "5 000 kb/s"). Proposal: a small `MediaInfoValues` helper in `mediainfo-common` that parses width, height, frame rate, bitrate, channel count and HDR format into numbers or enums, tested with recorded outputs from several mediainfo versions. `MediaInfoList` and `MediaInfoAnnouncer` can use it later. Switching the slave to `mediainfo --Output=JSON` would be more robust, but it changes the slave protocol, so it is left for a separate proposal.
- **Only the sample is seen** for archived releases. Bitrate measured on a short sample is only an approximation of the main file, so `media.bitrate` should only ever warn.
- **Off by default.** With `extensions` empty there is no `MediaInfoEvent` at all. Stage 3 then reports "no media data" (status `unknown`) and never fails a rule for lack of data.
- **Missing keys** (an older mediainfo without `HDR format`, a stream without `Writing library`) give `unknown` for that rule, never a failure.

### 4. Results and metadata

Each check run produces a `RulesCheckResult`, stored on the release directory under a new key `RulesCheckResult.RULESCHECK` ("rulescheck"), like `IMDBInfo` and `TvMazeInfo`:

- rule set name and version, time of each stage;
- per stage: `pass`, `fail`, `provisional`, `unknown` or `skipped`;
- the list of violations: rule id, stage, action, message, and whether it was overridden (by whom, when, why).

A new run of a stage replaces that stage's part. A `RulesCheckList` (`AddListElementsInterface`) can show a status entry in listings, for example `[RULES: tv-hd 2026-1 | 2 warnings]`, as a directory or file depending on `bar.directory`, like `mediabar.*`. It is off by default.

### 5. Actions

Each rule has one action. Unknown values fail the rule set.

| Action | Effect |
| --- | --- |
| `info` (default) | stored and logged in the audit log; announced only if the announce type is configured |
| `warn` | as `info`, plus a comment in the FTP reply of the command that triggered the check (`MKD`, or the `STOR` that completed the race), and the announce uses the warning theme key |
| `nuke` | release queued for a delayed nuke through autonuke (below). Never immediate |

A site-wide ceiling, `actions.max=info|warn|nuke` (default `warn`), downgrades stronger actions and logs what would have happened. This is the rollout switch: load a full rule set, watch the audit log, then raise the ceiling. Nothing nukes unless both the rule and the ceiling say so.

**Nukes go through autonuke.** The plugin provides an autonuke type `RulesCheckConfig` (`x.type=RulesCheck`), found by the existing reflection scan. Its `process()` fails a directory whose stored result has a non-overridden `nuke` violation. This reuses the delay, `x.minage`, `x.nuke.mult`, exclusions, `Approve.isApproved()`, debug mode, `SITE AUTONUKES`, and `NukeTask`'s re-check, so a release fixed, overridden or approved meanwhile is not nuked.

This was agreed on review: no timer of its own. One small additive autonuke change is needed, because the reason is fixed per entry: a protected `reasonFor(ConfigData, DirectoryHandle)` in `Config`, defaulting to `x.nuke.reason`, lets `RulesCheckConfig` give `rules tv-hd/2026-1 P2: archive volume sizes differ`. If autonuke is not loaded, `nuke` is downgraded to `warn` with a WARN.

**nukefilter** is left alone for now (long term, rule sets supersede it: see Decisions); sites can keep it or move `enforce.regex` lines into rule sets. If both act, the first nuke wins: the rules check skips `[NUKED]-` directories and autonuke's re-check sees the nuke.

### 6. Exemptions and overrides

- **Path and user:** a `perms.conf` path permission `rulescheckexempt <path> <users/groups>`, registered like `downloadinc`. Exempt users are still checked and reported, but never refused or nuked.
- **Release group:** `exempt.groups=` in a rule set skips releases with those `-GROUP` suffixes.
- **Approve:** `SITE APPROVE` already stops autonuke; the result records it.
- **Override:** `SITE RULESCHECK -override <dir> <rule-id|all> <reason>` is stored in the result and kept across re-checks while the rule set version is unchanged.

### 7. Audit log

A dedicated logger, `org.drftpd.rulescheck.audit`, routed to `logs/rulescheck.log` by the shipped log4j2 configuration: one line per violation, action taken or downgraded, refusal, queued nuke, override, and rule set load or failure (time, path, set and version, rule id, stage, action, user).

### 8. SITE commands

| Command | Default perms | What it does |
| --- | --- | --- |
| `SITE RULESET [path]` | `*` | Shows the rule set bound to the path (or the current directory): name, version, rules with id, check, action and message |
| `SITE RULESET -status` | `=siteop` | Loaded and disabled rule sets, with the `file:line` of the first error |
| `SITE RULESCHECK <dir>` | `=siteop` | Runs all stages now on stored data (VFS listing, stored `MediaInfo`), updates the result and prints it. `-n` prints without storing |
| `SITE RULESCHECK -name <name> [path]` | `=siteop` | Runs stage 1 on a name, without creating anything, so admins can test a rule set |
| `SITE RULESCHECK -override <dir> <id\|all> <reason>` | `=siteop` | See 6 |

Reloading uses the existing `SITE RELOAD`. The command definitions live in `config/commands/ftp/rulescheck.conf.dist` (and the IRC equivalent for `!ruleset`), in the same format as `autonuke.conf`.

### 9. Announces

A `RulesCheckAnnouncer` with types `rules.fail` (a stage failed) and `rules.nuke` (nuke queued). They are only active when configured in `irc.announce.conf`, like `store.bad`. The theme is `rulescheck.announcer.theme.default`, with variables `${ruleset}`, `${version}`, `${ruleid}`, `${stage}`, `${action}`, `${message}`, `${path}`, `${section}`, `${sectioncolor}`, `${user}`, `${group}`. User and group go through `RaceNameMasker`, so `hideuser.*` applies as it does for `BadFileAnnouncer`. Several violations of one stage are grouped into one line (up to `announce.max.rules`, default 3, then "+N more") to avoid flooding.

### 10. Performance

- **Stage 1** is string work on one name plus a cached path → rule set lookup, in the `MKD` hooks.
- **Stages 2 and 3** run on a single-thread executor owned by the plugin, fed by events and the settle timer; never in a transfer hook, never calling a slave. `queue.max` (default 1000) drops and logs the excess.
- **No new mediainfo runs**; the existing wait in `MediaInfoPostHook` is unchanged.
- **`SITE RULESCHECK`** works on one directory; no recursive form is proposed.

### 11. False positives

`actions.max=warn` and per-rule `info` by default; `unknown` is never a failure; `SITE RULESCHECK -name` and `-n` let admins try a set before enabling it; every report carries rule id and version, and overrides handle exceptions without disabling the rule.

### 12. Relation to other work

- **RFC 0006 (pzs-ng parity):** gaps 1, 2, 9 and 13 are implemented in zipscript as per-file, upload-time checks (`SECTION.audio.*`, `store.bad`, `banned.filenames`, `nfo.deny.*`). The rules check does not duplicate them; it works per release, after the fact. An MP3 rule set covers name and packaging; genre, year and bitrate stay in `AudioRules` (see open question 7).
- **Release-name tokenizer:** `ReleaseNameParser` (imdb) and `TvMazeParser` (tvmaze) each parse names privately; stage 1 would be a third. Proposal: one shared tokenizer (group, tokens, episode/year anchor, vocabulary matching) usable by these plugins, RFC 0005 (views by group), and a possible future generic metadata plugin (several providers instead of separate imdb and tvmaze plugins, with shared NFO parsing). NFO-content rules are out of scope here but would build on that shared NFO parsing.
- **Scripting:** none, deliberately; arbitrary checks belong to external hooks if those are added.

## Configuration

`config/plugins/rulescheck.conf.dist`:

```
# Release rules check. Off until enabled=true and at least one rule set is listed.
enabled=false
# Rule set files in config/plugins/rulescheck/, first matching binding wins
#ruleset.1=example-tv-hd.rules
# Strongest action actually taken: info, warn, nuke
actions.max=warn
# Minutes after race completion before the packaging result is final
pack.settle=10
# Announce provisional packaging results at completion too
pack.announce.provisional=false
# Status entry in listings
bar.enabled=false
bar.directory=true
announce.max.rules=3
queue.max=1000
# Limits applied while loading rule files (see Security considerations)
limits.file.kb=256
limits.rules=200
limits.regex.length=300
limits.regex.millis=50
```

Example rule file, `config/plugins/rulescheck/example-tv-hd.rules.dist`. It was written for this RFC as an illustration of the format. It is not taken from, and does not reproduce, any scene rule document. The values are placeholders that admins replace with their own.

```
# Example rule set written for DrFTPD. Not an official rule document:
# read the official rules at scenerules.org and write your own values.
name=example-tv-hd
version=2026-1
bind.1=/TV-HD/*
anchor=episode
exempt.groups=

vocab.flag=PROPER, REPACK, REAL, INTERNAL, DIRFIX
vocab.lang=MULTi, FRENCH, GERMAN
vocab.resolution=720p, 1080p, 2160p
vocab.source=WEB, WEB-DL, WEBRip, HDTV, BluRay
vocab.codec=x264, x265, H.264, H.265, H264, H265

rule.1.id=N1
rule.1.check=name.charset
rule.1.allowed=A-Z a-z 0-9 . _ -
rule.1.message=Only letters, digits, dot, underscore and dash are allowed

rule.2.id=N2
rule.2.check=name.required
rule.2.classes=resolution, source, codec
rule.2.message=Resolution, source and codec tags are required

rule.3.id=N3
rule.3.check=name.order
rule.3.classes=flag, lang, resolution, source, codec
rule.3.message=Tags are out of order

rule.4.id=N4
rule.4.check=name.group
rule.4.pattern=^[A-Za-z0-9]{2,20}$
rule.4.action=warn
rule.4.message=Missing or malformed -GROUP suffix

rule.5.id=P1
rule.5.check=pack.count
rule.5.glob=*.nfo
rule.5.min=1
rule.5.max=1
rule.5.message=Exactly one NFO is expected

rule.6.id=P2
rule.6.check=pack.archive
rule.6.glob=*.rar *.r[0-9][0-9]
rule.6.sizes=50, 100
rule.6.max.volumes=200
rule.6.message=Archive volumes have an unexpected size or count

rule.7.id=M1
rule.7.check=media.resolution
rule.7.map=720p:1280x720, 1080p:1920x1080, 2160p:3840x2160
rule.7.action=warn
rule.7.message=Resolution tag does not match the video stream

rule.8.id=M2
rule.8.check=media.codec
rule.8.map=x264:AVC+x264, x265:HEVC+x265, H264:AVC, H.264:AVC, H265:HEVC, H.265:HEVC
rule.8.message=Codec tag does not match the video stream
```

Rules without `action` take `info`. A site that later wants `P2` to nuke adds `rule.6.action=nuke`, raises `actions.max=nuke`, and adds `x.type=RulesCheck` to `autonuke.conf`.

Why this format: it is what admins already edit (`autonuke.conf`, `nukefilter.conf`, `zipscript.conf`). It needs no new library. It diffs cleanly line by line, and a numbered rule is easy to reference in a nuke reason. YAML or JSON would add a dependency and a second config style to the project, for structure that one level of numbering already covers.

## Upgrade / compatibility

- New plugin, `enabled=false` and no rule sets in the shipped config. Existing sites see no change: no hook acts, no metadata is written, no announce type is active.
- **autonuke:** one protected method with a default that returns `x.nuke.reason`. Existing config types and `autonuke.conf` files behave exactly as before. A regression test pins the reason of every existing type.
- **mediainfo:** `MediaInfoValues` is an additive helper. `MediaInfo` storage and the slave protocol are unchanged.
- **VFS:** one new metadata key on release directories. Not verified: how the master treats that key in the JSON files if the plugin is later removed. This must be checked before phase 1 is merged, and documented.
- **perms.conf:** one new optional directive. Without it nothing changes.
- 5.x only (JDK 25). Nothing here is proposed for 4.x.

## Security considerations

- **Rule files are admin input** in `config/`; no SITE command writes them. Loading is strict and bounded: `limits.file.kb`, `limits.rules`, `limits.regex.length`.
- **Regex denial of service.** Release names are user-chosen and Java regexes can backtrack catastrophically. Vocabulary and token checks are plain string comparisons; regex is only used by `name.regex`, `name.group` and globs, on input capped at 512 characters, through a `CharSequence` wrapper that aborts after `limits.regex.millis`. A timeout is `unknown` (never `fail`) with a WARN naming the rule, so the MKD hook has a bounded worst case and a bad pattern cannot refuse or nuke.
- **No network, no processes.** Only the VFS and stored metadata are read.
- **Refusals reveal rules**, by design: rule sets are not secret. `SITE RULESET` perms can be restricted in its command config.
- **Overrides and nukes** need `=siteop` by default and are audit-logged with the user name.

## Alternatives considered

| Alternative | Why not |
| --- | --- |
| Extend nukefilter with more key types | Its model is "pattern → nuke after a delay", global or per section. Adding ordering, vocabularies, packaging and media checks, warn-only actions and versions would replace most of it while having to keep its old keys working |
| Put everything in zipscript | Zipscript is per file at upload time and already large. Release-level checks after completion and mediainfo checks belong next to, not inside, it; zipscript keeps its upload-time checks |
| Ship ready-made rule sets for each scene category | They would be copies of third-party documents that change, and we would have to maintain them. Sites follow different subsets anyway. We ship the format and small examples |
| Scripting (JavaScript, exec hooks) for rules | Powerful but unbounded: security, performance and support cost. Data-only rules cover the common cases; exec hooks can cover the rest separately |
| YAML or JSON rule files | New dependency and a second config style; the numbered properties form is enough (see Configuration) |
| Own nuke timer, like `NukeFilterNukeTask` | Would duplicate autonuke's delay, re-check before nuke, debug mode and queue view |
| Refuse bad names at MKD (`action=refuse`) | Dropped on review: one wrong rule would block uploads during races. Bad names are flagged and nuked later; `dupecheck` keeps refusing dupes at MKD |

## Test plan

Unit tests (no VFS, no slave, as for `AudioRules` and `ReleaseRules`):

- **Rule file reader:** each error class (unknown key, duplicate key, unknown check, unknown action, bad regex, limits exceeded) rejects the file with the right `file:line`, keeps the last good version on reload, and leaves the set disabled at startup; literal backslashes.
- **Name parser:** episode, season pack, dated episode, year anchor, title words equal to vocabulary words, `H.264`/`WEB-DL`, no group.
- **Each check type**, including `unknown` paths; binding order; `actions.max` downgrades.
- **Regex limit:** a catastrophic pattern on a long name ends as `unknown` within the limit.
- **`MediaInfoValues`:** recorded outputs of at least three mediainfo versions (from synthetic files): cropped video, HDR, missing keys.
- **Autonuke:** `RulesCheckConfig.process()` on stored results; existing types keep their reason (regression test).

Integration on the test bed (master, Linux and Windows slaves, JDK 25):

1. `MKD` good and bad names in a bound section, a `Sample` subdir and an unbound section (not checked); check replies, announce, stored result, `SITE RULESET`, `SITE RULESCHECK -name`.
2. Break a loaded rule file and `SITE RELOAD`: the previous version keeps checking, WARN names `file:line`, other sets work; fix it and reload: the new version is used. Restart with the broken file: that set is disabled.
3. Fake release (SFV, dummy RAR volumes, NFO last): provisional at completion, final after `pack.settle`.
4. `extensions=mkv` on a slave with mediainfo: matching and mismatching synthetic samples.
5. Nuke with autonuke `debug=true`, then for real; override or `SITE APPROVE` before the delay: no nuke.
6. Plugin disabled: a race, nukefilter and autonuke behave as before.

## Phases

1. **Name check, report only:** rule file reader, stage 1, metadata, audit log, announcer, `SITE RULESET` and `SITE RULESCHECK` (including `-name`), actions `info` and `warn`. Shared tokenizer if open question 6 is accepted.
2. **Packaging:** stage 2 with the settle timer, listing status entry.
3. **Media:** `MediaInfoValues` in mediainfo-common, stage 3.
4. **Enforcement:** `RulesCheckConfig` for autonuke plus the reason hook, `rulescheckexempt`, overrides.

Each phase is its own PR with its `.conf.dist`, theme and documentation updates, and leaves the plugin off by default.

### Phase 1 as implemented

Differences from the text above, found while writing the code:

- **`SITE RULES` is taken.** The core already has it (and `!rules`), it shows `rules.txt`, and the master does not start when two config files define the same command. The commands are `SITE RULESET [path]`, `SITE RULESET -status` and `!ruleset`. `SITE RULESCHECK` is unchanged.
- **Only what works is accepted.** `action=nuke` and the `pack.*` and `media.*` checks reject the file with a message that says so, until their phase adds them. `actions.max=nuke` logs a WARN and acts as `warn`. The shipped example has name rules only.
- **Year anchor:** the last year before the first known tag, as `ReleaseNameParser` does, not the first year, so that `Blade.Runner.2049.2017` and `1917.2019` work.
- **No anchor in the name:** `name.required` fails and says so. `name.unique`, `name.order` and `name.unknown` give `unknown`, because title and tags cannot be told apart.
- **Regex time:** `limits.regex.millis` applies to each expression, and ten times that to all expressions of one check, so many slow rules cannot add up. A binding that times out leaves the release unchecked, with a WARN.
- **Plugin removed later** (listed as not verified under Upgrade): the directory still loads, its result is read as a plain map. `RulesCheckJsonTest` covers it.
- **Renames** (`RNTO`) are not checked again on their own yet (done in phase 4, below). The stored result has the name it was made for.

### Phase 2 as implemented

- **No FTP reply:** the packaging runs after the reply of the `STOR` that completes the race was sent, on the thread of the plugin, and the first result is only provisional. `warn` therefore only changes the announce for `pack.*` rules.
- **Final result:** `pack.settle` minutes after the race, and after the newest file. While an upload runs, a file is on a slave that is offline, or a file of the stored SFV or DIZ total is missing, the check is tried again later (12 times, then the result is `unknown`). In these cases the rules give `unknown`, never a failure.
- **State:** the releases that wait are saved in `userdata/rulescheck.json` and survive a restart. An entry is tied to the provisional result stored on the directory: a release that was wiped and made again, checked by `SITE RULESCHECK` or nuked meanwhile is dropped, and a renamed one is followed.
- **What starts it:** only the zipscript events. A zip release needs `stor.zip.integrity.check.enabled=true`, and a release whose SFV comes last has no event: use `SITE RULESCHECK <dir>`.
- **`pack.count`** counts in the release directory only, `pack.subdir.count` in the named subdirectories, `pack.forbidden` everywhere. `pack.archive` judges each archive (same base name, same directory) on its own.
- **`sizes`** are MiB as proposed, or bytes with a `B` (`50000000B`), because volumes are often made in round decimal sizes.
- **Broken lines and files:** a `ruleset.N` line with an invalid key or file name is a rejected rule set in `SITE RULESET -status` and in the log, it is not skipped in silence. As long as a rule set is rejected, no stored result is removed because "no rule set applies": the rejected one can be the one of that directory. A release that waits for its final result keeps waiting (12 tries).
- **Hidden names:** the packaging rules count files and directories that a `privpath` rule hides, but no detail, announce, log line or reply has their names ("2 hidden", "a hidden file"). Hidden means hidden from anyone, also when the user who asks could see them, because the detail is stored. A release that is hidden itself, or is below a hidden directory, is not announced; `logs/rulescheck.log` has a `NOT ANNOUNCED` line for each. A `privpath` line that lets everyone in, or everyone but some users (`*`, `!=leech *`), hides nothing here.
- **Announces:** a `${...}` in a name is text, it is not replaced.
- **Status entry:** `[RULES: tv-hd 2026-1 | 2 warn, 1 info]`, or the state (`pass`, `provisional`, `unknown`, `skipped`). The text is in `themes/ftp/rulescheck.list.theme`.

### Phase 3 as implemented

- **Several media files:** every media file in the release counts, and a rule fails only when all of them fail it. When some pass, or when there is one that nothing is known about, the rule gives `unknown`. Nothing is known about a file with a video extension (or one that mediainfo has read in another file of the release) without mediainfo data, one that is being uploaded, damaged, replaced since it was read, or listed in the stored SFV and still missing. So a release with an `mkv` never fails when `extensions=` of mediainfo only has `mp4`.
- **Without the mediainfo plugin** the rules check works, but a rule file with a `media.*` rule is rejected and `SITE RULESET -status` says why.
- **No tag, nothing to compare:** a name without any of the tags of a rule passes. When the tags cannot be told from the title (no anchor), or two tags of `media.resolution` or `media.codec` are in the name, the rule gives `unknown`.
- **`media.hdr`** takes `map=<tag>:<format>` with `hdr` (any), `hdr10`, `hdr10plus`, `dolbyvision` and `hlg`. HDR10+ video also satisfies `hdr10`, not the other way round. Without `HDR format` only the transfer characteristics are used: `PQ` or `HLG` satisfy `hdr`, `BT.709` fails it, and everything else is `unknown`. HDR without a tag in the name is not reported.
- **`media.audio`** takes `multi=<tags>` and `map=<tag>:<language>`. A stream without a language gives `unknown` instead of a failure.
- **`media.framerate`** gives `unknown` for a variable frame rate.
- **Repeated results:** each file of a release starts the check, but a result that says the same as the stored one is not logged or announced again.
- **`MediaInfoValues`** is tested with the output of one real version (26.12, synthetic files). The formats of older versions are written by hand in the tests, not recorded.

### Phase 4 as implemented

- **When a release is nuked:** autonuke asks the plugin when it queues the nuke and again right before it. It is nuked only if `actions.max=nuke`, the stored result is final and was made for the current name, and a fresh check with the same rule set version still fails the same rule with `action=nuke`. No result (time limit, a slave with a file offline for a `pack.*` rule, missing media data), any rejected rule file, an exempt user, a user that cannot be looked up, `SITE APPROVE` or an override: no nuke.
- **Separate from the other autonuke types:** the plugin hands its releases over to the `RulesCheck` entries of `autonuke.conf`. The other types never see these, and an item of another type is never nuked for a broken rule. A release can so have two items in `SITE AUTONUKES`, one of the other types and one of the rules check; `SITE DELQUEUE` removes both, and the first nuke ends the other. `SITE AUTONUKESCAN` does nothing for the `RulesCheck` type. How the other types work among themselves is unchanged.
- **Right before the nuke** only the `RulesCheck` entry that queued it is asked (after a reload: the entries of that type), with its `section`, `dated` and `maxage`. The first due time stays when the directory changed since, as for the other types, so an uploader cannot postpone the nuke by changing the release. Only a directory with the same name that was created later than the one queued gets a due time of its own, with `minage` and `nuke.delay`.
- **Lost by doubt:** if autonuke looks at a release while a rule file is rejected or the rule gives no result (for a `pack.*` rule also while a slave with a file of the release is offline), it drops the release from its queue for good. The nuke does not come back when the slave is online or the file is fixed: only `SITE RULESCHECK <dir>` queues it again.
- **Downgrade:** when autonuke is missing, has no `RulesCheck` type for the section or excludes the directory, when `maxage` or `dated` of that type is over, when the release is approved, and in the cases above that are known at the check, `nuke` becomes `warn` and the announce does not speak of a nuke. The log and `SITE RULESCHECK` say why.
- **Queue:** the release is put in the queue of autonuke when the violation is stored. These releases are also saved in `userdata/rulescheck-nukes.json`, and given back to autonuke once after a restart. With any kind of rule this waits until every slave with a file of the release is online, no upload runs in it and no file of its SFV is missing, and gives up after an hour. The delay counts from the last change of the directory at the moment autonuke first looks at it. As for every type, that is not before the directory was left unchanged for `minage` (120 minutes by default). `SITE DELQUEUE` removes them for good, also when the master is stopped right after it. After a crash or a kill, one that was removed less than 30 seconds before is queued again.
- **`action=nuke` is refused for `media.bitrate`:** the bit rate of a short sample is only a guess.
- **Overrides** hold for one version of a rule set, and are removed when the release is checked with another version of the same set. They stay when no rule set or another one applies for a while (the release is moved out and back), and nothing stored is removed while a rule file is rejected. An overridden rule is still checked and shown by `SITE RULESCHECK`, but not announced or acted on. There is no command to take an override back.
- **Renames:** `RNTO` checks the name again at once, with the warnings in the reply, and the packaging and media results when there are some. The same happens on `SITE PRE`.
- **Announce:** without a line of its own for the path, `rules.nuke` goes where `rules.fail` goes. The `default` type does not count here, so `rules.fail` with the destination `null` keeps both off IRC.
- **`rulescheckexempt`** looks at the user who made the release directory.

## Decisions from review

Answered by the maintainer on 2026-12-18; the proposal above already follows them.

1. **Separate plugin or inside zipscript?** A new `rulescheck` plugin.
2. **Refuse at `MKD`?** No. `dupecheck` refuses dupes at `MKD`; bad names are flagged and nuked later. The `refuse` action was removed. glftpd is similar: by its documentation it has no built-in release-name rules; names are refused at `MKD` only by `path-filter` (per-group regexes on creation and rename) or by an admin script run through `pre_dir_check`.
3. **Small autonuke change?** Yes: nukes reuse autonuke's delay, re-check and approve handling.
4. **Broken file on reload?** Keep the last good version of the set until the file is fixed, with a WARN.
5. **Literal values and an own line reader?** Acceptable.
6. **Audio content (`MP3Info`, `FlacInfo`)?** Stays in zipscript (`SECTION.audio.*`); rule sets only check names and packaging for audio.
7. **nukefilter's future?** Rule sets supersede it in the long term. nukefilter keeps working unchanged; once rule sets cover its cases (name regexes and nuke after a delay), its documentation points to rules check and a migration note shows how to turn `nukefilter.conf` entries into `name.regex` rules with `action=nuke`. Removing it is a separate, later decision.

## Open questions

1. Should the release-name tokenizer move now into a shared module used by imdb, tvmaze and the rules check (and later RFC 0005 and a generic metadata plugin)? The maintainer is not sure yet. Proposal: phase 1 keeps it inside `rulescheck`, and it moves to a shared module only when a second plugin needs it.
