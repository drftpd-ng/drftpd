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
- **`EPSV`:** when the setting is on and a slave serves the transfer, `doEPSV` asks the slave to listen, as for `PASV`, and replies with the extended tuple. The address comes from the slave's `pasv_addr` (in short RFC 5952 form for IPv6), so it uses the same per-slave setting as `PASV` today.
- **Slaves:** they need an IPv6 passive address to serve IPv6 clients in passive mode: an IPv6 `pasv_addr`, or, to keep an IPv4 one for `PASV`, a second per-slave setting `pasv_addr6` (an IPv6 literal, checked by `SITE SLAVE SET`). `EPSV` picks the address of the family the client asks for (`EPSV 1`/`EPSV 2`), else of its control connection, else the other one; `PASV` and `CPSV` keep the IPv4 one. Without an IPv6 address, the reply uses net-prt 1 with the IPv4 address. A host-name `pasv_addr` still gives its first address only, so adding an AAAA record changes nothing until `pasv_addr6` is set.
- **Refusals and family:** an explicit `EPSV 1` or `EPSV 2` is checked against the slave's passive addresses before the slave listens. The slave is chosen as for `PASV`, without looking at the family, so `EPSV 2` gets `522 (1)` when the chosen slave has no IPv6 address, even if another slave could serve the file over IPv6. A refused `EPSV` keeps the `PRET`, its file, `REST` and an earlier `EPRT`/`PORT` address; a successful one replaces an earlier `EPRT`/`PORT` address. A repeated `PASV` or `EPSV` aborts the slave listen of the previous one.
- **Error replies:** `EPSV` uses the codes of the draft's table (section 4.8): `503` without a `PRET` (or after a refused `PRET` of another command), `425` when no slave can serve the transfer or the chosen slave can't do the TLS data connection, `522` for a refused net-prt, and `500` with the hint for clients without the extension. `PASV` keeps its existing codes (`500`, `450`, `421`, `502`).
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
- **2026-12-16: two addresses per slave.** A slave has at most one passive address per family: `pasv_addr` as today, plus an optional `pasv_addr6` for IPv6. Condition from the maintainer: it must be tested so that it does not break transfers, so `pasv_addr` keeps its exact meaning and nothing changes for sites that don't set `pasv_addr6`.
- **2026-12-17: IPv6 first, as an option.** `prioritize_ipv6` in master.conf (0 or 1, default 0). With 1, a bare `EPSV` announces the slave's IPv6 address when it has one, else its IPv4 one; explicit `EPSV 1`/`EPSV 2`, `PASV` and `CPSV` are unchanged. It is a switch and off by default because IPv6 routes are not always the better ones. Slave selection still ignores the address family: the slave is chosen at `PRET`, before the client says which protocol it wants.
- **2026-12-16: IETF.** The draft will be filed as an individual Internet-Draft with two co-authors, intended status **Informational**, once the extension is proven end to end (a real client, an IPv6 slave). Until then it stays in the repository.

## Open questions

1. ~~Should drftpd implement the server side in the same release as RFC 0001 (#523), or as a second step?~~ Decided: in the same release (see Decisions).
2. ~~Do we submit the draft to the IETF datatracker as an individual Internet-Draft, or keep it as a drftpd document?~~ Decided: submit, later (see Decisions).
3. ~~Experimental or Informational?~~ Decided: Informational (see Decisions).
4. ~~Should `pasv_addr` become two settings (one IPv4, one IPv6) per slave, or allow a list?~~ Decided: two settings, `pasv_addr` and `pasv_addr6` (see Decisions). Follow-up decided 2026-12-17: no family-aware slave selection; instead a `prioritize_ipv6` switch for the address of a bare `EPSV` (see Decisions).
5. Should the server accept `OPTS EPSV ADDRESS` before login, or only after?
