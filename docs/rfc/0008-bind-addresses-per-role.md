# RFC: Bind addresses per role for the master and the slaves

2026-12-12

## Summary

Let admins choose a different local address for each kind of socket: FTP clients, the slave link and data connections. Today one key per process sets them all.

- **Status:** Draft. All open questions are answered. Phase 1 is merged into 5.0 ([PR #760](https://github.com/drftpd-ng/drftpd/pull/760)). Phase 2 is merged ([PR #773](https://github.com/drftpd-ng/drftpd/pull/773)), without the default advertised address, which waited for question 6 and is now implemented, see "Default advertised address as implemented". Phase 3 is implemented, see "Phase 3 as implemented".
- **Addresses:** [#752](https://github.com/drftpd-ng/drftpd/issues/752). It builds on [PR #725](https://github.com/drftpd-ng/drftpd/pull/725) (fail closed on an invalid `master.ip` / `bind.ip`).
- **Scope:** local (bind) addresses of the master and the slaves. Advertised addresses (`pasv_addr`) stay as they are, apart from a new default and a warning described below. The IPv6 advertising side is [RFC 0007](https://github.com/drftpd-ng/drftpd/pull/689) (EPSV ADDRESS).

The existing keys stay, and each new key defaults to them. A site that sets none of the new keys behaves exactly as today.

## Motivation

A common layout puts the FTP port on a public address and the slaves on a private network or a VPN. With one key per process, this layout can't be expressed:

- On the master, `master.ip` sets the FTP listener **and** the slave listener (`master.bindport`). Binding the FTP port to the public address puts the slave port on the public address too. Leaving `master.ip` unset puts both on every interface.
- On a slave, `bind.ip` sets the link to the master **and** the data connections to clients. A slave can't reach the master over a VPN and serve clients from its public interface while binding either one explicitly.

Admins work around this with firewall rules, or by leaving everything on `0.0.0.0`. The slave port is then reachable from the internet, protected only by TLS, the slave's IP masks and (when set) certificate pinning.

Other setups also need more than one address:

- **Dual stack:** listen for FTP on an IPv4 and an IPv6 address, but not on every interface.
- **NAT and virtual IPs:** bind to a failover address (keepalived, `ip_nonlocal_bind`) that may not be up on this host yet.

## Background

### What the keys control today

| Process | Key | Socket | Code |
| --- | --- | --- | --- |
| Master | `master.ip` (master.conf) | FTP control listener (`master.port`) | `Master.boot()` |
| Master | `master.ip` | Slave listener (`master.bindport`) | `SlaveManager.run()`: `createServerSocket(_port, 0, Master.getBindIP())` |
| Master | `master.ip` | The master's own `PASV`/`EPSV` listeners, for listings (`pasv_ports` range) | `DataConnectionHandler`, `PassiveConnection` |
| Master | `master.ip` | Source address of the master's active (`PORT`/`EPRT`) connections | `TransferState`: `new ActiveConnection(..., Master.getBindIP())` |
| Slave | `bind.ip` (slave.conf) | Source address of the link to the master | `Slave` constructor: `_socket.bind(...)` |
| Slave | `bind.ip` | The slave's `PASV` listeners (`slave.portfrom`/`slave.portto`) | `BasicHandler`, `PassiveConnection` |
| Slave | `bind.ip` | Source address of the slave's active connections to clients | `BasicHandler`, `ActiveConnection` |

With PR #725, a value that can't be resolved stops the process at startup, `master.ip` is resolved once, and a change at `SITE RELOAD` is logged as needing a restart. Each key holds one address.

### Bind address and advertised address

The address a socket binds to and the address given to clients are separate settings:

- **Per slave:** the slave property `pasv_addr` (`SITE SLAVE <name> SET pasv_addr ...`). `RemoteSlave.getPASVIP()` returns it, or, when unset, **the address the slave connected from**.
- **Master:** `pasv_addr` in perms.conf, for the master's own `PASV` replies.

RFC 0001 proposed `pasv_addr6`. RFC 0007 carries the slave's `pasv_addr` in the `EPSV` reply and asks, in its open question 4, whether `pasv_addr` should become one setting per address family. This RFC doesn't change how addresses are advertised; it follows whatever RFC 0007 decides.

### Out of scope

- The sitebot already has its own `bind.host` (irc.conf).
- HTTP clients (IMDB, TVMaze and others through `HttpUtils`) have no bind option. They make outgoing connections only and can be handled later.
- `Ident.java` is dead code.

## Proposal

### New keys

Each new key defaults to the existing key of its process. Unset or empty means "use the existing key", including when that one is unset (all interfaces).

| Process | Key | Sockets | Default | Several addresses |
| --- | --- | --- | --- | --- |
| Master | `master.ip` (existing) | FTP control listener | all interfaces | yes, one listener each |
| Master | `master.slave.ip` | Slave listener on `master.bindport` | `master.ip` | yes, one listener each |
| Master | `master.data.ip` | The master's own passive listeners and active connections | `master.ip` | yes, one is picked per connection |
| Slave | `bind.ip` (existing) | Default for the two keys below | all interfaces | yes, through the keys below |
| Slave | `bind.master.ip` | Source address of the link to the master | `bind.ip` | yes, one is picked |
| Slave | `bind.data.ip` | The slave's passive listeners and active connections | `bind.ip` | yes, one is picked per connection (see below) |

The special value `*` means "all interfaces". It lets a site set `master.ip` and still leave one role on every interface, for example `master.data.ip=*`.

### Value format

- A comma-separated list of IP literals or host names: `master.ip=203.0.113.10, 2001:db8::10`.
- Host names are resolved once, at startup; the first address returned is used. To bind several addresses, list them.
- `*` stands alone. A list that mixes `*` with addresses is refused.
- Empty entries (`a,,b`), duplicates and zone ids (`fe80::1%eth0`) are refused.

### Several addresses: listeners and outgoing connections

A **listener** that is only accepted (FTP, slave link) opens one socket per address, all on the same port. Each socket gets its own accept thread; they share everything else.

A socket that serves **one connection** binds one address, chosen by the peer's address family:

| Socket | Peer | Address chosen |
| --- | --- | --- |
| Master active connection | The client's `PORT`/`EPRT` address | The first address of `master.data.ip` in the same family |
| Master passive listener | The client of this session | The control connection's own address when it is in the list (`EPSV` requires it), else the first address in its family: `PASV` then names that address and `EPSV` is refused. With `pasv_addr` in perms.conf, `PASV` uses that address when it is in the list, else (behind a NAT) the first one of its family, and `EPSV` is not refused behind a NAT |
| Slave link to the master | `master.host` | The first address of `bind.master.ip` in the family of the master's address |
| Slave active connection | The client's address, from the master's `connect` | The first address of `bind.data.ip` in the same family |
| Slave passive listener | The address the master announces to the client (phase 3) | The first address of `bind.data.ip` in the same family (see below) |

When no address of the right family is in the list, the connection is refused with a clear error. That's what happens today, as a bind/connect family mismatch, but with a worse message. It never falls back to an unbound socket.

Before phase 3, the slave's `listen` command carried only flags, so a slave didn't know which family the client would use, and a slave passive listener uses the first address of `bind.data.ip`. Phase 3 adds the family to `listen`, as the master knows which `pasv_addr` it will advertise (RFC 0007).

### Fail closed and startup only

The rules of PR #725 apply to every new key, through the same `BindAddress` helper, extended to lists:

- A value that can't be parsed or resolved stops the process at startup, with an error naming the key, the entry and the file.
- Each address is checked at startup with a test bind on an ephemeral port, which is closed at once. A listener's real bind already fails at startup; the test bind catches source addresses too, which today would only fail at the first transfer. A test bind honours `net.ipv4.ip_nonlocal_bind` / `net.ipv6.ip_nonlocal_bind`, so a virtual IP that isn't up yet still works where the kernel allows it. A check against `NetworkInterface` would refuse it.
- All keys are read once, at startup. `Master.checkBindIPOnReload()` is generalised to `master.ip`, `master.slave.ip` and `master.data.ip`: a change at `SITE RELOAD` logs which key changed and that a restart is needed, and the old addresses stay in use. The slave reads slave.conf at startup only, as today.

### The `pasv_addr` pitfall

A slave without `pasv_addr` is advertised to clients at the address it connected to the master from. When the master link moves to a VPN (with `master.slave.ip`, `bind.master.ip`, or only by pointing `master.host` at the master's VPN address), that address becomes the VPN address, and clients are told to connect to a private address. Transfers fail, and nothing in the logs says why.

This RFC handles it in two steps:

1. **Warning (phase 1).** When a slave without `pasv_addr` connects from a private, loopback, link-local or shared (`100.64.0.0/10`, used by CGNAT and some VPNs) address, the master logs a warning naming the slave, the address it will advertise and the command to fix it (`SITE SLAVE <name> SET pasv_addr <address>`). `SITE SLAVE <name>` shows where the advertised address comes from: "pasv_addr" or "address the slave connected from". Sites whose clients really are on the private network can ignore the warning, so it isn't an error.
2. **New default (phase 2).** When `bind.data.ip` is set to specific addresses, the slave sends them to the master at connect time. The master then uses them as the default advertised address, in this order: `pasv_addr` if set, then the slave's `bind.data.ip` addresses, then the address the slave connected from. A `bind.data.ip` that is unset or `*` sends nothing, so the default stays as today. An address that isn't reachable from outside (behind NAT) still needs `pasv_addr`; the warning above still applies to it. A private address is not used when the slave connects from a public one, see question 6.

## Configuration

master.conf, next to `master.ip`:

```
# Local address(es) for each role. Each key defaults to master.ip.
# A comma-separated list binds every address (listeners) or picks the one of the peer's family (data).
# '*' means all interfaces. An invalid value stops the master. Read at startup only.
#master.ip=203.0.113.10
#master.slave.ip=10.8.0.1
#master.data.ip=203.0.113.10
```

slave.conf, next to `bind.ip`:

```
# bind.ip is the default for bind.master.ip and bind.data.ip.
#bind.ip=xxx.xxx.xxx.xxx
# Source address of the link to the master (for example a VPN address).
#bind.master.ip=10.8.0.2
# Passive listeners and active connections to clients.
#bind.data.ip=198.51.100.20
```

### SITE STATUS

Today `status.netinfo` shows `FTP listening on ${net.bindip}:${net.port}`, on FTP only, because IRC output can go to a public channel. The proposal keeps that rule and adds:

| Variable | Value |
| --- | --- |
| `net.bindip` | The FTP listener addresses, comma-separated, or `0.0.0.0` for all interfaces (unchanged for a single address) |
| `net.slavebindip`, `net.slaveport` | The slave listener addresses and `master.bindport` |
| `net.databindip` | The addresses of `master.data.ip` |

The default theme gets one more line for the slave listener. Values are the addresses resolved at startup, not the text of the config, as PR #725 already does for `net.bindip`. `SITE SLAVE <name>` shows the slave's `bind.data.ip` addresses once phase 2 sends them.

## Upgrade / compatibility

- No change for a site that sets none of the new keys: every socket binds as today. This is pinned by a test that compares the resolved addresses of each role with and without the new code, for `master.ip` unset, set to one address, and set to a host name.
- `master.ip` and `bind.ip` keep their meaning: "the address for everything", unless a role key overrides it. A single address in them is read exactly as before.
- A list in `master.ip` or `bind.ip` is new. An older version given a list would fail to resolve it and, with PR #725, refuse to start, rather than silently listen everywhere.
- **Mixed versions (phase 2):** the slave's `bind.data.ip` addresses are sent in an optional field. An old master ignores it; a new master with an old slave keeps today's default. The field is part of the handshake (question 6).
- **Slave IP masks:** a slave whose link moves to a VPN connects from a new address. Its masks (`SITE SLAVE <name> ADDMASK`) must match that address, or the master refuses it ("is not a valid ip for"). The upgrade notes say so.
- Notes go to `UPGRADING.txt` and `MAJORCHANGES.txt`, and the keys to the `.dist` files.

### Migration example: public FTP, slaves on a VPN

1. Master: `master.ip=203.0.113.10`, `master.slave.ip=10.8.0.1`.
2. Each slave: `master.host=10.8.0.1`, optionally `bind.master.ip=10.8.0.x`.
3. Each slave: `SITE SLAVE <name> ADDMASK *@10.8.0.x`, and `SITE SLAVE <name> SET pasv_addr <public address>` (phase 1), or `bind.data.ip=<public address>` (phase 2).
4. Restart the master and the slaves; `SITE STATUS` and `ss -ltn` show port 1099 on `10.8.0.1` only.

## Security considerations

- **Slave port off the public interface.** This is the main gain: the slave port can be closed to the internet without relying only on the firewall. A firewall is still recommended.
- **Unchanged checks.** TLS on the slave link, the slave's IP masks (`checkConnect`) and certificate fingerprint pinning (`checkCertificate`) work as today; they check the connection, not the local address.
- **Fail closed.** A typo never widens what is exposed: an invalid value stops the process, and a list never falls back to all interfaces. `*` must be written explicitly.
- **No new input from clients.** The family choice uses the client's address, already checked by `PORT`/`EPRT`; it only selects among addresses the admin listed.
- **Advertised addresses.** The phase 2 default sends the slave's own configured addresses to the master over the TLS link. The master only uses them where it uses `pasv_addr`: replies to clients and transfers between slaves. They are read after the slave's mask and certificate are checked, and are still checked strictly, see "Default advertised address as implemented".
- **SITE STATUS** shows the new addresses on FTP only, like `net.bindip`, because IRC output can be public.

## IPv6

- A list per role allows one IPv4 and one IPv6 address for each listener.
- Data sockets pick the address of the peer's family, which fits `EPRT` and the `EPSV` rule that data uses the control connection's address.
- Advertising stays with `pasv_addr` and RFC 0007. Whether `pasv_addr` becomes one setting per family is RFC 0007's open question 4; phase 2's default from `bind.data.ip` follows its answer.
- Zone ids are refused: a link-local address with a zone is not a useful bind address for FTP or slaves, and the master already drops zone ids before sending addresses to slaves (RFC 0001).

## Implementation phases

1. **`master.slave.ip`, and the `pasv_addr` warning.** Master only, no protocol change. This alone covers the main use case, since the slave's link usually goes to the VPN by routing once `master.host` points at the master's VPN address. 5.0 only: 4.0.x is feature-frozen, and a new config key is a feature.
2. **`master.data.ip`, `bind.master.ip`, `bind.data.ip`, lists in every key, and the new `pasv_addr` default.** Needs the optional field on the slave link.
3. **Family-aware slave passive listeners.** `listen` gets the family the master will advertise, together with RFC 0007 and the `pasv_addr` per family decision.

### Default advertised address as implemented

The last part of phase 2, after the answer to question 6.

- **Field.** `HandshakeWrapper` has one more optional text field, next to the versions: the addresses of `bind.data.ip` as literals, separated by commas, in the order of the setting, 16 at most. The `serialVersionUID` stays the same, so an old master ignores the field and a new master reads nothing from an old slave. `bind.data.ip` unset, `*`, `0.0.0.0` or `::` sends nothing, and `bind.ip` is never sent.
- **Checks on the master.** At most 16 entries and 736 characters, IP literals only (no name is looked up), no unspecified, multicast or reserved address. One wrong entry and the whole field is ignored, with a WARN that doesn't repeat the text; the default then stays the address the slave connected from.
- **Order.** `pasv_addr` if set: nothing of `bind.data.ip` is used then, not even for the other family. Else, for each family, the first address of `bind.data.ip`, the one the slave's passive listener uses (phase 3), else the address the slave connected from. For IPv6, `pasv_addr6` comes first.
- **NAT.** An address of `bind.data.ip` that is private (RFC 1918, `fc00::/7`, link-local, loopback or `100.64.0.0/10`) is not used when the slave connects from a public address, whatever the family of that one. This is decided for each family: with `bind.data.ip=192.168.1.5, 2001:db8::20` and a public IPv4 connection, IPv4 clients get the connection address and IPv6 clients `2001:db8::20`. The master logs an INFO line for an address it doesn't use.
- **Loopback.** A loopback address is only used for a slave that connects from a loopback address, as no other host can reach it.
- **Private on both sides:** `bind.data.ip` is used. The master can't tell a VPN from a NAT or a container inside a private network, so a slave behind such a NAT needs `pasv_addr`.
- **No address of the family in `bind.data.ip`.** The slave can't listen there. An IPv4 connection address is still announced for `PASV`, so the slave refuses and the master tries another one, as before. An IPv6 connection address isn't, so `EPSV ADDRESS` clients get the IPv4 address.
- **Where one address is needed** (transfers between slaves, `SITE SLAVES MORE`, `SITE SLAVE`): the one of the family the slave connected with; the other one only when `bind.data.ip` has no address of that family.
- **Shown:** `SITE SLAVE <name>` names the source ("bind.data.ip of the slave") and lists the addresses the slave sent; the `pasv_addr` warning and `SITE DOCTOR` look at the address clients are given.

### Phase 3 as implemented

- **Field.** `listen` was `<encrypted>:<client mode>`. The master adds an optional third field with the RFC 2428 number of the family, `1` (IPv4) or `2` (IPv6): `false:false:2`. An older slave reads the first two fields only. With an older master the field is missing and the slave uses its first address, as in phase 2; it logs one WARN if the list has both families. When this was written phase 2 had no optional field on the link (question 6), so there was none to follow.
- **Which family.** The one of the address the master announces, not of the client: `pasv_addr` or `pasv_addr6`, chosen by RFC 0007's rules for `PASV`, `CPSV`, a bare `EPSV`, `EPSV 1`, `EPSV 2` and `epsv_prefer_ipv6`. Bouncers and IPv6 clients sent to an IPv4 address need no special case, and an IPv4-mapped address counts as IPv4. An address that doesn't resolve sends no field. RFC 0007's decision stands: two settings per slave, and a slave selection that doesn't look at the family.
- **Transfers between slaves** (jobs) send the family of the destination's `pasv_addr`, the address the source connects to.
- **Refusal.** Without an address of the family, the slave answers with an `IOException` before it takes a port. The master keeps it online and tries another slave, as for a slave without a free port; without another one `PASV` gives `450` and `EPSV` `425`, and `EPSV` keeps the `PRET`. An unknown value in the field is refused the same way.
- **One address in `bind.ip`, `bind.data.ip` unset:** the listener uses it whatever the family, as before the role keys. A relay in front of such a slave may translate IPv6 to IPv4, and a site that sets none of the new keys must not change. The check applies to `bind.data.ip` and to a list in `bind.ip`.
- **Limit.** The slave gets the family, not the address. With several addresses of one family, the one in `pasv_addr` must come first.
- The startup warning of phase 2 for a list with both families is removed.

## Alternatives considered

| Alternative | Why not |
| --- | --- |
| Interface names (`master.slave.ip=eth0`, `wg0`) | Interfaces have several addresses, change at runtime and differ per OS (Windows names). The admin would still need to say which address. Could be added later on top of the same lists. |
| Bind everything to `0.0.0.0` and rely on firewall rules | What sites do today. It works, but one mistake in the firewall exposes the slave port, and it doesn't help sites that can't control the firewall (some VPS or container hosts). |
| One key per socket (FTP, slave, master passive, master active, slave passive, slave active, master link) | More precise but twice as many keys, and no real use case needs passive and active on different addresses. |
| Lists in `master.ip` / `bind.ip` only, no role keys | Solves dual stack, not the main use case. |
| Bind each data listener on every address of the list | Each passive port would be taken on every address, and the advertised address already decides which one the client uses. |
| Change the default of `pasv_addr` without a warning | Silent behaviour change for sites whose clients are on the private network. |

## Test plan

Each phase is tested on the test bed before its PR, on JDK 25 (5.0).

### Unit tests

- `BindAddress` lists: single address unchanged, list, `*`, `*` mixed with addresses, empty entry, duplicate, zone id, unresolvable entry (error names key and entry), host name resolved once.
- Defaults: each role key unset, empty and set, with `master.ip` / `bind.ip` unset, set and listed; the result equals today's for every combination without role keys.
- Family choice: IPv4 peer, IPv6 peer, IPv4-mapped IPv6 peer, no address of the right family (refused, not unbound).
- Reload: a change of each master key logs the restart warning and keeps the startup addresses.
- `pasv_addr` warning: logged for private, loopback, link-local and `100.64.0.0/10` connect-from addresses without `pasv_addr`; not logged when `pasv_addr` is set or the address is public.
- Phase 3: the family sent for `PASV`, `CPSV`, `EPSV`, `EPSV 1`/`2`, IPv4 and IPv6 clients and an IPv4-mapped `pasv_addr`; the address the slave picks; no field; no address of the family (another slave is used, no port is taken, the slave stays online); one address in `bind.ip` as before.
- Phase 2: default order (`pasv_addr`, then `bind.data.ip`, then connect-from), private and public addresses on each side for each family, a field with wrong content, and an old slave or an old master without the field.
- `SITE STATUS` variables on FTP and not on IRC.

### Test bed scenarios

1. No new keys: `ss -ltn` and a `PASV`, `PORT`, `EPSV` and `EPRT` transfer give the same result as before the change.
2. Public FTP, slaves on a private address: `master.ip` on the LAN address, `master.slave.ip` on the WSL2 / VPN address. Port 1099 listens on the VPN address only; a slave connects; `PASV` transfers work with `pasv_addr` set, and the warning appears without it.
3. Slave over a VPN, clients on its public side: `bind.master.ip` and `bind.data.ip` on different addresses; check the source addresses with `ss -tn` during an active transfer and the listener address during a passive one.
4. Dual stack: `master.ip=<IPv4>,<IPv6>`; log in over both; listings with `EPSV` over both; `EPRT` from an IPv6 client uses the IPv6 source address.
5. Fail closed: a typo in each new key stops the master or slave with an error naming the key; `*` mixed with an address is refused.
6. Virtual IP: with `ip_nonlocal_bind=1`, a key set to an address not yet on the host starts; with `0`, it stops at startup.
7. `SITE RELOAD` after changing `master.slave.ip`: warning logged, listener unchanged until restart.

## Open questions

1. Are the key names right (`master.slave.ip`, `master.data.ip`, `bind.master.ip`, `bind.data.ip`), or should they follow another scheme, for example `master.ftp.ip` with `master.ip` kept only as the default? **Answered by the maintainer (2026-12-19):** the names are right.
2. Should lists be allowed in `master.ip` and `bind.ip` themselves, or only in the new keys? **Answered by the maintainer (2026-12-19):** lists are allowed in every IP setting, `master.ip` and `bind.ip` included, as proposed (phase 2).
3. Is the `*` value for "all interfaces" acceptable, or should an explicit `0.0.0.0` / `::` be used? (In Java these bind one family only on some systems.) **Answered by the maintainer (2026-12-19):** `*` is acceptable.
4. Should host names be refused in the new keys and only IP literals accepted, so there is no DNS dependency at startup? **Answered by the maintainer (2026-12-19):** host names are allowed, and a failed lookup stops the process at startup, as for an invalid value (PR #725).
5. Should phase 1 go to 4.0.x as well as 5.0, or only to 5.0? **Answered in review:** 5.0 only, as 4.0.x is feature-frozen. The `pasv_addr` warning stays with phase 1.
6. Phase 2: how should the slave send its `bind.data.ip` addresses to the master: a new field in the handshake, a property sent after connect, or something else that an old master ignores? **Answered by the maintainer (2026-12-24):** an optional field in `HandshakeWrapper`, like the version fields. One condition: if `bind.data.ip` is private and the slave connects from a public address, keep advertising the connect address, or slaves behind NAT break.
7. Should the `pasv_addr` warning also be sent to the sitebot (admin channel), or only logged? **Answered by the maintainer (2026-12-19):** only logged.
