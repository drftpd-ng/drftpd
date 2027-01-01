# RFC: Passive-mode transfers to slaves over IPv6 (EPSV ADDRESS)

2026-12-10

## Summary

Let the IPv6 passive-mode reply (`EPSV`) name the slave that serves a transfer, so IPv6 clients can download and upload in passive mode, not only in active mode.

- **Status:** Draft. Decided: ships in 5.0 together with IPv6 phase 1 (RFC 0001, #523); see Decisions.
- **Addresses:** [issue #19](https://github.com/drftpd-ng/drftpd/issues/19), "IPv6 support". It follows option (b) of [RFC 0001](0001-ipv6-phase1.md) (IPv6 phase 1, PR #523).
- **Scope:** a protocol extension, written up as an Internet-Draft in the same format as the PRET draft: [`drafts/draft-mackay-ftp-pret-ipv6-00.txt`](drafts/draft-mackay-ftp-pret-ipv6-00.txt). This file summarises it and lists the decisions needed for drftpd.

## Motivation

In drftpd, file data flows between the client and a slave, not the master. With IPv4 the `PASV` reply carries the slave's address, after the client has announced the transfer with `PRET`. With IPv6 the client uses `EPSV`, whose reply ([RFC 2428](https://www.rfc-editor.org/rfc/rfc2428)) carries only a port: the client always connects to the master. So [RFC 0001](0001-ipv6-phase1.md) refuses `EPSV` for file transfers and sends IPv6 clients to active mode (`EPRT`).

Active mode fails for the many clients behind NAT or firewalls that don't accept incoming connections. It also affects IPv4 clients that try `EPSV` first, such as curl and lftp, and `EPSV ALL` makes file transfers impossible.

## Proposal

The extension is opt-in for each session, so clients that don't ask for it see exactly RFC 2428 behaviour.

1. **FEAT:** the server lists ` EPSV ADDRESS`.
2. **OPTS:** the client sends `OPTS EPSV ADDRESS ON`, and the server replies `200`.
3. **Reply:** after `PRET`, `EPSV` may answer with the slave's protocol and address, in the tuple format `EPRT` already uses:

   ```
   C> PRET RETR movie.mkv
   S> 200 OK, planning for upcoming download
   C> EPSV
   S> 229 Entering Extended Passive Mode (|2|2001:db8::20|6446|)
   ```

4. **Master transfers** (listings) keep the standard `(|||port|)` reply.
5. **Address family:** it may differ from the control connection's: an IPv6 client can be sent to an IPv4-only slave (`|1|192.0.2.30|7001|`).
6. **Clients without the extension** keep the RFC 0001 behaviour: `500` with a hint to use `EPRT`, and the `PRET` is kept for the fallback.
7. **`EPSV ALL`** becomes usable on distributed servers, because file transfers no longer need `PASV` or `PORT`.

The draft gives the full rules (ABNF, client and server requirements, error replies), the security considerations and the alternatives that were considered.

## Changes in drftpd (after RFC 0001 / PR #523)

- **`FEAT`** lists `EPSV ADDRESS`, and **`OPTS EPSV ADDRESS ON|OFF`** stores the setting in the session.
- **`EPSV`:** when the setting is on and a slave serves the transfer, `doEPSV` asks the slave to listen, as for `PASV`, and replies with the extended tuple. The address comes from the slave's `pasv_addr` (IPv4, or IPv6 when that is what it holds) or its optional `pasv_addr6` (IPv6), by family as described under "Slaves" (in short RFC 5952 form for IPv6); `PASV` keeps using `pasv_addr`.
- **Slaves:** they need an IPv6 passive address to serve IPv6 clients in passive mode: an IPv6 `pasv_addr`, or, to keep an IPv4 one for `PASV`, a second per-slave setting `pasv_addr6` (an IPv6 literal, deliberately stricter than `pasv_addr`, which `SITE SLAVE SET` stores unchecked: it refuses host names, `::`, multicast, zone ids and the IPv4-mapped, IPv4-compatible and IPv4-translated forms; loopback, link-local, unique local and global addresses are accepted, though a remote client can't use a link-local `fe80::` address without a zone). `EPSV` picks the address of the family the client asks for (`EPSV 1`/`EPSV 2`), else the IPv6 one when `epsv_prefer_ipv6=1`, else that of its control connection's family, else the other one; `PASV` and `CPSV` keep the IPv4 one. Without an IPv6 address, the reply uses net-prt 1 with the IPv4 address. A host-name `pasv_addr` still gives its first address only, so adding an AAAA record changes nothing until `pasv_addr6` is set.
- **Refusals and family:** an explicit `EPSV 1` or `EPSV 2` is checked against the slave's passive addresses before the slave listens. The slave is chosen as for `PASV`, without looking at the family, so `EPSV 2` gets `522 (1)` when the chosen slave has no IPv6 address, even if another slave could serve the file over IPv6 (see open question 4). A refused `EPSV` keeps the `PRET`, its file, `REST` and an earlier `EPRT`/`PORT` address; a successful one replaces an earlier `EPRT`/`PORT` address. A repeated `PASV` or `EPSV` aborts the slave listen of the previous one.
- **Error replies:** `EPSV` uses the codes of the draft's table (section 4.8): `503` without a `PRET` (or after a refused `PRET` of another command), `425` when no slave can serve the transfer or the chosen slave can't do the TLS data connection, `522` for a refused net-prt, and `500` with the hint for clients without the extension. The `503` without a `PRET` applies to every client, with or without the extension. `PASV` keeps its existing codes (`500`, `450`, `421`, `502`). The new codes are untested with real clients (cbftp, FlashFXP, lftp), in particular `425` instead of `450`.
- **`CEPR ON|OFF`**, the command of glFTPd for the same purpose, is accepted as well, for clients that know it and not this extension. File transfers then behave as with `OPTS EPSV ADDRESS ON`; listings name the master's address too, unlike rule 4 above, because that is what CEPR promises. `FEAT` lists `CEPR`. It is not part of the draft.
- **No change** to the master–slave protocol beyond RFC 0001: `listen` already returns the port, and the master builds the reply.

## Security considerations

- **Consent.** RFC 2428 left the address out of `EPSV` partly so that servers can't direct clients to arbitrary hosts. The extension only brings this back for clients that ask for it, and `PASV` has always worked this way.
- **Literal addresses only.** The address is always a literal, so a reply can't trigger DNS lookups.
- **Client guidance.** The draft recommends that clients refuse loopback, link-local and unspecified addresses, and ports below 1024.
- **TLS.** A client that requires TLS session resumption on the data connection can't resume the master's session on a slave. That's already true for `PASV` with `PRET`, and the draft documents it.

## Alternatives considered

| Option | Why not |
| --- | --- |
| `LPSV` (RFC 1639) | Experimental, an awkward byte format, no FEAT negotiation, almost no client support |
| Always fill in the `EPSV` address | Breaks strict RFC 2428 clients, and gives every client server-chosen addresses without consent |
| A new command (for example `DPSV`) | New reply format and client code; loses `EPSV ALL` semantics |
| Relay data through the master | Defeats the distributed design |
| Active mode only (RFC 0001) | Fails behind NAT and firewalls |

## Test plan

- An IPv6 client with the extension: `PRET RETR` and `EPSV` give an extended reply with the slave's address, and the download works. The same for `STOR`.
- `PRET LIST` and `EPSV` give the standard `(|||port|)` reply, and the master serves the listing.
- An IPv6 client and an IPv4-only slave: the reply has net-prt 1 and the transfer works.
- A client without the extension: the RFC 0001 behaviour is unchanged (`500` with a hint, and the `PRET` is kept).
- `EPSV ALL`, then the extension, then a file transfer works.
- `OPTS EPSV ADDRESS` with a bad argument gives `501`, and `OFF` restores the standard reply.
- A test client (or a patched lftp or curl) implementing the client side, to check interoperability.

## Decisions

- **2026-12-10: release.** The server side ships in **5.0, together with IPv6 phase 1** (RFC 0001, #523), not as a later step. A 5.0 IPv6 server therefore offers both active mode (`EPRT`) and passive mode through the extension from the start.
- **2026-12-19: reply codes.** Decided by the maintainer: the draft is the reference for reply codes. Where the draft's error table (section 4.8) and the code disagree, the code moves to the draft, and every code `EPSV` uses is listed in that table. `PASV` is outside the extension and keeps its codes.
- **2026-12-19: IETF submission waits for a real site.** Decided by the maintainer: the draft is not submitted to the IETF datatracker until the extension has been confirmed to work on a real site, with real clients, not only on the test bed. That covers `EPSV ADDRESS` itself, `pasv_addr6` (#732) and `epsv_prefer_ipv6` (#733), against the test plan above. Until then the draft stays a drftpd document.
- **2026-12-19: intended status Informational.** Decided by the maintainer: when the draft is ready for submission, its intended status is *Informational*, not *Experimental*. The "Intended status" line of the draft changes at that point, together with the real-site confirmation above.
- **2026-12-19: two passive addresses per slave, as merged.** Decided by the maintainer: keep the design merged in #732 and #733. Each slave has `pasv_addr` (IPv4, as before) and an optional `pasv_addr6` (an IPv6 literal); slave selection stays family-unaware (the slave is chosen at `PRET`, before the client names a family), so `pasv_addr6` should be set on every slave or on none; and `epsv_prefer_ipv6` stays an off-by-default, site-wide switch for sites whose users reach the master over IPv4 but have IPv6. Changes after 5.0.0 would need a migration, so the real-site test decides whether anything changes before then.

## Open questions

1. ~~Should drftpd implement the server side in the same release as RFC 0001 (#523), or as a second step?~~ Decided: in the same release (see Decisions).
2. Do we submit the draft to the IETF datatracker as an individual Internet-Draft, or keep it as a drftpd document and ask client authors (lftp, curl, FileZilla, glftpd-oriented clients) to adopt it? Not before the extension has been confirmed on a real site (see Decisions, 2026-12-19); the question stays open until then.
3. ~~The draft's intended status is *Experimental*. Is that acceptable, or should it aim for Informational?~~ Decided: Informational, set when the draft is ready for submission (see Decisions).
4. ~~Should `pasv_addr` become two settings (one IPv4, one IPv6) per slave, or allow a list? Proposed in #732 (to be confirmed by the maintainer): two settings, `pasv_addr` as today and an optional `pasv_addr6`, so nothing changes for sites that don't set `pasv_addr6`. Still open: should `EPSV 2` prefer a slave that has an IPv6 address, instead of refusing when the chosen one has none? Proposed in #733 (to be confirmed by the maintainer): no family-aware slave selection, since the slave is chosen at `PRET`, before the client says which protocol it wants; instead an off-by-default `epsv_prefer_ipv6` switch in master.conf that gives a bare `EPSV` the slave's IPv6 address even on an IPv4 control connection, a deliberate deviation from the SHOULD in 4.5 item 3 of the draft.~~ Decided: kept as merged in #732 and #733 (see Decisions).
5. Should the server accept `OPTS EPSV ADDRESS` before login, or only after?
