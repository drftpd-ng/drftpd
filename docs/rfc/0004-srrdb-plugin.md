# RFC: srrDB plugin (building SRR files for releases)

2026-11-20

## Summary

A new plugin builds a ReScene `.srr` file for a release once its race is complete, by asking each slave for the RAR headers and small files it holds and assembling them on the master. Uploading to srrdb.com comes in a second phase.

- **Status:** Phase 1 implemented (`src/plugins/srr`); phase 2: samples implemented, see [Phase 2 as implemented](#phase-2-as-implemented). See [Decisions](#decisions).
- **Addresses:** [issue #137](https://github.com/drftpd-ng/drftpd/issues/137), "Plugin : srrDB"
- **Scope:** phase 1, build `.srr` files locally from RAR volumes and stored files. Phase 2, sample `.srs` files, lookup and optional upload to srrdb.com, is outlined.

## Motivation

An SRR file lets anyone holding the extracted content rebuild the original RAR volumes bit for bit, and lets a site check a release against the srrDB archive. The issue asks for SRRs generated as releases arrive, and optionally uploaded to [srrdb.com](https://www.srrdb.com/).

In the issue thread, a maintainer of pyReScene (the reference SRR tool) explains that **all** RAR volumes have to be processed, and suggests that the master builds the SRR from metadata the slaves provide. Another commenter notes that reading every volume would not work if all volumes had to be on one slave. This RFC follows the pyReScene suggestion: each slave parses only the volumes it holds, and nothing large moves between machines.

## Background

### What an SRR contains

An SRR file uses RAR-style blocks. Descriptions below follow the pyReScene documentation; exact block layouts are to be checked against it during implementation (**unverified** in detail here).

| Block | Content |
| --- | --- |
| SRR header | Format marker and the name of the creating application |
| Stored files | Small files from the release kept whole: `.nfo`, `.sfv`, and optionally `.jpg`, `.png`, `.cue`, `.log`, `.m3u` |
| SRR RAR file | The name of a RAR volume; the RAR blocks that follow belong to it |
| RAR blocks | Every header block of that volume (marker, archive header, file headers, sub-blocks, end of archive), with the packed file data and recovery record data left out |
| Sample `.srs` (optional) | A stored file built from the sample video or audio: container structure without media data, plus track signatures (pyReSample) |
| OSO / ISDb hash (optional) | Needs the first and last 64 KB of the archived file |

Packed data is left out because it is the content itself; the headers, with their CRCs, sizes and flags, are what cannot be recreated. Each volume has its own headers, so one missing volume means the SRR cannot rebuild the set. This is why every volume must be read.

Reading headers is cheap: in a scene RAR volume the headers are at the start and the end, and the packed data in between is skipped with a seek using the size in the file header. The cost is a few small reads per volume, not a full read of the file.

### What DrFTPD has today

- **Plugins with a slave part** follow one pattern: a master-side issuer extending `AbstractIssuer` (`src/core/common/.../protocol/`) sends a command, a slave-side handler extending `AbstractHandler` (`src/core/slave/.../protocol/`) and registered with `SlaveProtocolCentral` answers with an `AsyncResponse` subclass. Examples: `IMDBIssuer`/`IMDBHandler` (reads an NFO on the slave), `MediaInfoIssuer`/`MediaInfoHandler`, `ZipscriptHandler.handleSfvFile()`.
- **The master–slave link** carries Java-serialised objects (`ObjectOutputStream` in `Slave`), so a response can hold a byte array of a few KB without any new framing.
- **Where files are:** `FileHandle.getSlaves()` returns the slaves holding a file. Volumes of one release are often spread over several slaves.
- **Race completion:** there is no dedicated "race complete" event. `SFVAnnouncer` (`zipscript-master`) listens to `SFVMemberTransferEvent`, checks `getSFVStatus().isFinished()` and marks the directory with the `SFV_COMPLETE` metadata key.
- **No RAR parsing** exists in the code base today, and there is no command that lets the master write a file on a slave; the basic slave commands (`BasicHandler`) are transfer, delete, rename, checksum, remerge and similar.

## Proposal

### Components

```mermaid
sequenceDiagram
    participant Z as Zipscript (SFV complete)
    participant M as Master: SrrBuilder
    participant S1 as Slave 1
    participant S2 as Slave 2
    Z->>M: SFVMemberTransferEvent, isFinished()
    M->>S1: srrRarHeaders(r00..r14)
    M->>S2: srrRarHeaders(rar, r15..r29)
    M->>S1: srrStoredFile(.nfo, .sfv)
    S1-->>M: header bytes per volume, file bytes
    S2-->>M: header bytes per volume
    M->>M: order volumes by SFV, write .srr
```

Proposed new module `src/plugins/srr` with `srr-common`, `srr-master` and `srr-slave`, like the IMDB and mediainfo plugins:

- **Slave: `SrrHandler`.** `handleRarHeaders(path)`: opens the volume, walks the RAR blocks, copies each header block and skips packed data and recovery record data; returns the volume name, size and the header bytes. `handleStoredFile(path, maxBytes)`: returns the content of a small file, refusing files above `maxBytes`. Both are read-only.
- **Master: `SrrIssuer`, `SrrBuilder`.** On completion, for each file in the SFV, pick an online slave from `FileHandle.getSlaves()`, request its headers, request the stored files, then write the blocks in SFV order (which is the volume order).
- **RAR parser:** a small Java implementation of block walking for RAR 4, following pyReScene's algorithm so unusual archives are handled the same way. RAR 5 support depends on what the SRR format and pyReScene support (**unverified**); phase 1 skips RAR 5 releases with a log line.

### When to build

- After the race completes: the first `SFVMemberTransferEvent` whose `SFVStatus.isFinished()` is true, in a configured section, queued on a single worker thread with a delay (default 30 s) so late NFOs and sample folders are included.
- `SITE SRR <dir>` builds or rebuilds on demand.
- Not rebuilt automatically when files change later; nuked releases are skipped.

### Storage

Phase 1 stores SRRs on the master, outside the VFS, in a configurable directory mirroring the section path: `srr/<section>/<release>.srr`. This needs no new slave write command and does not change the release directory, its listing, dupe checks or statistics.

Putting the SRR into the release directory (as a file on a slave) is attractive for users but needs a new "write file" slave command and decisions about owner, credits and SFV checks; see open questions.

### Phase 2

- **Samples:** build an `.srs` from the `Sample/` directory on the slave holding it (needs a port of pyReSample's container parsing for MKV, MP4, AVI; reads the whole sample, typically tens of MB).
- **Lookup:** query srrDB for the release name; if it exists, compare our volume CRCs with srrDB's to flag bad or modified releases, and skip upload.
- **Upload:** optional, off by default, with account credentials in the plugin config. srrDB documents a read API (search, details); the upload method for automated clients, and whether srrDB accepts automated uploads, is **unverified** and must be agreed with the srrDB operators first.

## Configuration

`srr.conf.dist` (proposal):

```
# Sections where SRRs are built
#section.1=MOVIES-X264
srr.dir=srr
build.delay.seconds=30
# Stored files to include (regex on file name)
stored.include=(?i).*\.(nfo|sfv|jpg|png|cue|log|m3u)$
stored.max_kb=512
# Phase 2
#srrdb.lookup=false
#srrdb.upload=false
#srrdb.upload.delay.hours=24
#srrdb.username=
#srrdb.password=
```

## Upgrade / compatibility

- The plugin is built by default. With no section in `srr.conf` it builds nothing on its own; only `SITE SRR` does.
- Every slave must run a build that contains the plugin, even when no section is configured, as with the other plugins that have a slave part: the master lists `SrrProtocol` at the handshake and refuses a slave that lacks it. Upgrade the slaves together with the master. (This replaces the earlier draft text, which assumed a slave without `SrrHandler` would only answer with an error.)
- Mixed slave versions are handled the same way as for other plugin handlers.

## Security considerations

- **Parsing untrusted files on slaves.** RAR volumes are uploaded by users and may be crafted. The parser must bound every size it reads, refuse header blocks above a limit, and never allocate based on an unchecked length.
- **Stored file size** is capped (`stored.max_kb`), so a `.jpg` of 2 GB cannot be pulled over the slave link.
- **Path handling:** the master only asks for files that exist in the VFS of the release; the slave resolves them through its roots as other handlers do.
- **Uploading leaks information.** An upload to srrDB shows that the site has the release, and when. Some sites and groups forbid this. Upload must be off by default, with a delay option, and only by explicit choice of the site.
- **Credentials** for srrDB are stored in the plugin config and never logged or announced.

## Alternatives considered

| Alternative | Why not |
| --- | --- |
| Copy all volumes to one slave and run pyReScene there | Moves gigabytes per release and needs Python on slaves |
| Build the SRR on the slave holding most volumes | Still needs the others' headers sent to it; the master is the natural place to combine |
| Use an existing Java RAR library (junrar) | Built for extraction; would need changes to give raw header bytes, and its licence terms need review (**unverified**) |
| Store SRRs as VFS metadata | Bloats the VFS JSON files by tens of KB per release |

## Test plan

- Unit tests for the RAR block walker against small RAR 4 sets generated in tests, including multi-volume, recovery record, comment and old-style volume names (`.rar`, `.r00`).
- Build an SRR from a test release and verify it with pyReScene (`srr -l` to list, and a reconstruct from the extracted content) outside CI.
- Distribution test: volumes spread across two test slaves; one slave offline gives an "incomplete" result, not a broken SRR.
- Crafted RAR headers with huge sizes or truncated blocks are rejected without large allocations.

## Decisions

Answers to the open questions below, taken for phase 1:

1. **Storage:** SRRs live on the master, outside the VFS, in `srr.dir/<section>/<release path>.srr` (`srr.dir` defaults to `srr`). There is no new slave write command; the release directory, its listing, dupe checks and statistics are unchanged. Each path segment is percent-encoded the same way on every OS (`SrrStore.encodeSegment`, used by both automatic builds and `SITE SRR`): `%` becomes `%25`, characters Windows forbids become `%XX`, the first letter of a Windows device name with any extension is encoded (`Con.Air.1997...` becomes `%43on.Air.1997...`), and a trailing dot or space is encoded (`name.` becomes `name%2E`). The mapping is one to one and reversed by decoding every `%XX`. Names that differ only in case still share a file on a case-insensitive file system.
2. **srrDB:** no upload and no lookup in phase 1. The plugin has no network code at all.
3. **RAR versions:** RAR 1.5 - 4.x only. A release whose volumes carry the RAR 5.0 signature (`Rar!\x1A\x07\x01\x00`) is skipped with one INFO line per release. The SRR format description (0.2, 2013) does not describe RAR 5 archives, so adding them is not a small change and is left for later.
4. **Parsing:** written from the format descriptions, not ported from pyReScene: the RAR technical notes 3.00 and 4.00 (as kept in pyReScene's `dev-docs/rar/`) for the block headers, and pyReScene's `dev-docs/srr_spec.txt` (SRR format 0.2) for the SRR blocks and for which RAR blocks keep their data. The recovery record subblock (type 0x7a) is recognised by its name `RR`, read with the file header layout.
5. **CRC mismatches:** no announce of CRC mismatches against srrDB.

Other phase 1 choices:

- Volumes are those listed in the release SFV. Archives keep their SFV order; inside an archive volumes are sorted by volume number (`.rar` before `.r00`, `partN` numerically), because many SFVs are sorted by name.
- Stored files come from the release directory only (no subdirectories); the SFV is always stored, other files match `stored.include` and must be at most `stored.max_kb` (hard cap 8 MiB on the slave).
- Limits on the slave: at most 1 MiB of SRR data and 100,000 blocks per volume, 64 KiB of padding after the end of archive block. Encrypted headers, unknown block types and truncated blocks fail the build.
- Automatic builds are not repeated when the SRR already exists; `SITE SRR <dir>` rebuilds. When a slave holding a needed file is offline, the build is retried (`retry.delay.seconds`, `retry.max`) and then given up with a WARN line.

## Phase 2 as implemented

### Samples

`samples.enabled=true` (off by default) adds an `.srs` file to the SRR for each video in the `Sample` directory, as the stored file `Sample/<name>.srs`.

- **Slave command:** `srrSample` (path, maximum size) returns the content of the SRS file, or "no data" with a reason, or "busy". The slave decides on the format by content: MKV, MP4 or AVI.
- **Sources:** written, not ported, from RFC 8794 (EBML), RFC 9559 (Matroska), ISO/IEC 14496-12 (MP4), Microsoft's RIFF and AVI descriptions, and section XII of pyReScene's `dev-docs/srr_spec.txt` for the two SRS data blocks. That section refers to pyReSample for the rest (where the blocks go in each container, which elements lose their data, their element IDs); this was read there. pyReScene has the MIT licence, which is compatible with the GPL.
- **Track signature:** the first 256 bytes of the track, the default of the format. In an MKV it is longer, like in pyReSample: it grows in steps of 256 bytes, up to 39 steps (9984 bytes), while its last 64 bytes are ASCII, for any track, because many videos start with the same encoder options as text. A track that is still text after that (subtitles) gets 256 bytes. The match offset is 0 (unknown): the full video is packed in the RAR volumes and is not searched.
- **Not supported, no SRS file:** WMV, VOB, M2TS, FLAC and MP3 samples; fragmented MP4, `stz2` boxes, version 1 `tkhd` boxes, more than one `mdat` box, or `mdat` data that belongs to no track; more than one `movi` list (OpenDML) in an AVI; more than one segment, elements of unknown size other than the segment, or EBML lacing with a single frame in an MKV. The format description does not settle these, or pyReSample cannot rebuild them.
- **Hostile files:** the file is read once from start to end through a buffer of up to 1 MiB. Elements are walked one after the other without recursion, every size is checked against the file, at most 4 MiB of container data and 128 tracks are kept, and the file is at most 512 MiB. Anything else ends as "no data".
- **Transfers first:** one sample at a time per slave, in the thread of that command, at most 16 MiB per second and 45 seconds. With 4 samples a build can take about 3 minutes; `SITE SRR` answers after 30 seconds that it is still running.
- **Renames meanwhile:** Windows refuses to rename a directory with an open file, so the slave opens the sample for each read and closes it again. A sample that was moved, deleted or changed meanwhile (size or modification time) is answered as "busy". The file stays closed for at least as long as it was open, and for 50 ms or more, also on a busy disk (very short reads, up to 10 ms in total, count as one); reads are 64 KiB to 1 MiB long, depending on the speed of the disk. A rename that hits a read is tried again by the slave every 20 ms for about one second, so it finds such a moment. The price is that a busy disk has to give about 10 MiB per second for a sample of 200 MiB, and 27 for 512 MiB, or the 45 seconds are over and there is no SRS file.
- **Older slaves:** a slave without the `srrSample` command stays online, and its samples are left out with one WARN line and no retry.
- **Never at the cost of the SRR:** a sample without data is left out with an INFO line. When a sample cannot be read yet (slave offline, busy or too slow, upload not finished), the SRR is written without it at once. Later tries (`retry.delay.seconds`, `retry.max`) ask only for the missing samples and replace the SRR when all are there, or on the last try with those it has. They never remove the SRR, and leave it alone when `SITE SRR` or an admin wrote or changed it meanwhile. What waiting builds keep in memory is limited to 64 MiB in total; above that a later try reads everything again. `SITE SRR` does not try again, and always replaces the SRR with what can be read at that moment. At most 4 samples per release.

## Open questions

1. Where should SRRs live: on the master outside the VFS (proposed), or as a file in the release directory on a slave?
2. Should the plugin be allowed to upload to srrDB at all, and only after srrDB's operators confirm automated uploads are welcome?
3. Is RAR 4 only acceptable for phase 1, given what the scene uses today?
4. Should the RAR parsing be ported from pyReScene (licence compatibility with GPL v2 to confirm) or written from the format description?
5. Should phase 2 lookups flag CRC mismatches against srrDB in the race announce, which would make srrDB a release validator?
