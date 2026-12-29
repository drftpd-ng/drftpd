# RFC: IRCv3 support in the sitebot

2026-12-24

## Summary

Decide which IRCv3 extensions the sitebot should support after SASL. There is no "full IRCv3" to reach, so this RFC lists every extension, keeps the few that help a bot that announces and runs commands, and proposes them in three small phases.

- **Status:** Draft, scope agreed on 2026-12-24: phases A, B and C for 5.1, with B after A has been in a release. Not implemented yet.
- **Addresses:** no open issue. The original request, [#57](https://github.com/drftpd-ng/drftpd/issues/57), is closed; its SASL part exists, and SASL EXTERNAL and SCRAM are being done separately for 5.0.
- **Scope:** the `sitebot` plugin, its `irc.conf` and one new command. Master only. Target 5.1.

Everything is off by default. On a server without these extensions the bot works as today.

## Motivation

- **An FTP user is recognised on IRC by `nick!user@host`.** When the host changes, commands stop working until the user links it again, with `SITE INVITE` on FTP or with `!ident`, which sends the FTP password over IRC. Many networks have accounts, and the server can tell the bot which account sent a line.
- **The bot can't read message tags**, which most of the useful extensions need.
- **If services are away when the bot connects, it stays logged out** after they return, until it reconnects.

It won't help everywhere. Checked live on 2026-12-24:

- Libera.Chat: `account-notify away-notify batch chghost extended-join multi-prefix sasl tls account-tag cap-notify echo-message invite-notify labeled-response message-tags no-implicit-names server-time`
- OFTC, and one EFnet server: `multi-prefix` only

**On EFnet and OFTC, nothing in this RFC helps.**

## Background

### How the bot works today

- **Negotiation.** `SiteBot.connectOnce()` sends `CAP LS 302` only when SASL is configured, and `SaslNegotiator` requests only `sasl`. It ignores `CAP NEW` and `CAP DEL`, and it stops when registration ends.
- **Parsing.** `SiteBot.handleLine()` takes the first word of a line as the sender. A line that starts with `@tags` would be misread. The registration loop and the `WHOIS` loop in `connectOnce()`, and the `PING` checks, make the same assumption. Only `SaslNegotiator.parse()` skips tags.
- **Identity.** `UserDetails` looks up the FTP user whose `IRCIDENT` holds exactly `botname|nick!user@host`. `!ident`, `!invite` and `SITE INVITE` set it, `UNIDENT` clears it. `getUserDetails()` drops a cached entry when the same nick comes from another `user@host`. A nick change seen by the bot keeps the entry.
- **Commands.** `CommandThread` calls `UserDetails.getFtpUser()` when the command runs, which can be later than when the line arrived.

### There is no "full IRCv3"

The [IRCv3 specifications page](https://ircv3.net/irc/) says that specifications are released when they are stable, and that the old bundles (3.1, 3.2) are no longer made. We found no certification there or in the [FAQ](https://ircv3.net/faq). The set grows, and several documents are still marked work-in-progress, with a warning against production use.

### All extensions

**Have** is the state in 5.0. "Do", "maybe" and "no" are our proposal.

| Extension | Have | Verdict | Use for the bot |
| --- | --- | --- | --- |
| [Capability negotiation](https://ircv3.net/specs/extensions/capability-negotiation), `cap-notify` | for `sasl` only | **do** (A) | base for the rest |
| [message-tags](https://ircv3.net/specs/extensions/message-tags) | no | **do** (A), parsing only | `account-tag` needs the format. The capability itself is not requested: it adds tags and `TAGMSG` sent by other users |
| [standard-replies](https://ircv3.net/specs/extensions/standard-replies) | no | **do** (A) | log `FAIL` and `WARN`, which are dropped silently today |
| [account-tag](https://ircv3.net/specs/extensions/account-tag) | no | **do** (B) | names the sender's account on each line, private messages included |
| [chghost](https://ircv3.net/specs/extensions/chghost) | no | **do** (B) | keeps the user's session when their host changes; without it, servers should simulate a quit and join |
| [account-notify](https://ircv3.net/specs/extensions/account-notify) | no | maybe | drops cached details at logout; not needed for security, as each line is checked |
| [extended-join](https://ircv3.net/specs/extensions/extended-join) | no | no | account at join; the tag on the command is more recent |
| [WHOX](https://ircv3.net/specs/extensions/whox) | no | no | asks for accounts in a channel; same reason |
| [account-extban](https://ircv3.net/specs/extensions/account-extban) | no | no | ban by account; the bot only bans for unencrypted text |
| [SASL 3.1](https://ircv3.net/specs/extensions/sasl-3.1) | PLAIN | done | EXTERNAL and SCRAM: separate work |
| [SASL 3.2](https://ircv3.net/specs/extensions/sasl-3.2) | mechanism list | **do** (C) | log in again when services return |
| [Bot mode](https://ircv3.net/specs/extensions/bot-mode) | by hand (`nick.usermodes`) | **do** (C) | marks the bot as a bot, with the mode letter the server gives |
| [UTF8ONLY](https://ircv3.net/specs/extensions/utf8-only) | default charset is UTF-8 | maybe | warn when `charset` is something else |
| [STS](https://ircv3.net/specs/extensions/sts) | no | no | moves clients to TLS; the admin already sets `use_ssl`, and certificates are verified by default |
| [SNI](https://ircv3.net/docs/sni) (guideline) | yes, on verified connections | done | right certificate |
| [multi-prefix](https://ircv3.net/specs/extensions/multi-prefix) | no | no | all channel ranks of a user; the bot doesn't use ranks for permissions |
| [userhost-in-names](https://ircv3.net/specs/extensions/userhost-in-names) | no | no | the bot learns the host from each line |
| [no-implicit-names](https://ircv3.net/specs/extensions/no-implicit-names) | no | no | the bot uses the list of users |
| [away-notify](https://ircv3.net/specs/extensions/away-notify), [Monitor](https://ircv3.net/specs/extensions/monitor), [extended-monitor](https://ircv3.net/specs/extensions/extended-monitor), [setname](https://ircv3.net/specs/extensions/setname) | no | no | away state, online state and real names are not used |
| [invite-notify](https://ircv3.net/specs/extensions/invite-notify) | no | no | shows invites of other users, which `onInvite()` would take for its own |
| [echo-message](https://ircv3.net/specs/extensions/echo-message) | no | no | the bot would read its own lines as messages |
| [batch](https://ircv3.net/specs/extensions/batch), with [netsplit](https://ircv3.net/specs/batches/netsplit) and [chathistory](https://ircv3.net/specs/batches/chathistory) types | no | no | groups lines for display |
| [labeled-response](https://ircv3.net/specs/extensions/labeled-response) | no | no | matches replies to requests; needs `batch`, and only `WHOIS` would use it |
| [server-time](https://ircv3.net/specs/extensions/server-time), [message-ids](https://ircv3.net/specs/extensions/message-ids) | no | no | for history and replies |
| [reply](https://ircv3.net/specs/client-tags/reply), [typing](https://ircv3.net/specs/client-tags/typing), [channel-context](https://ircv3.net/specs/client-tags/channel-context) | no | no | display in chat clients |
| [WebIRC](https://ircv3.net/specs/extensions/webirc), [WebSocket](https://ircv3.net/specs/extensions/websocket) | no | no | for web gateways and browsers |
| [STARTTLS (`tls`)](https://ircv3.net/specs/deprecated/tls) | no | no | deprecated |

Work-in-progress documents, all **no** until they are stable:

- [multiline](https://ircv3.net/specs/extensions/multiline) and [client-batch](https://ircv3.net/specs/extensions/client-batch): messages with several lines. The only ones worth a second look later, for long command output.
- [chathistory](https://ircv3.net/specs/extensions/chathistory), [read-marker](https://ircv3.net/specs/extensions/read-marker) and [message-redaction](https://ircv3.net/specs/extensions/message-redaction): history.
- [extended-isupport](https://ircv3.net/specs/extensions/extended-isupport) and [network-icon](https://ircv3.net/specs/extensions/network-icon): server details before login, and an icon.
- [account-registration](https://ircv3.net/specs/extensions/account-registration): creating an account, which is done once, by hand.
- [channel-rename](https://ircv3.net/specs/extensions/channel-rename), [pre-away](https://ircv3.net/specs/extensions/pre-away), [oper-tag](https://ircv3.net/specs/extensions/oper-tag), [metadata](https://ircv3.net/specs/extensions/metadata) and [react](https://ircv3.net/specs/client-tags/react): not used by an announce bot.

## Proposal

Each phase is its own PR. B and C need A, but not each other. Nothing else is planned: a later need gets its own proposal.

### Phase A: negotiation and tags (medium)

- **One parser** for tags, sender, command and parameters, used by `handleLine()`, both loops of `connectOnce()` and the `PING` checks. Lines without tags give the same result as today.
- **Tags** as in [message-tags](https://ircv3.net/specs/extensions/message-tags): keys are case-sensitive, an empty value equals a missing one, and `\:`, `\s`, `\\`, `\r`, `\n` are unescaped. A lone `\` at the end, or before another character, is dropped. Unescaped values can hold line breaks, so they are never sent to IRC or logged as they are.
- **Limits:** 8191 bytes for the tags, 512 for the rest. A line with longer tags is dropped and logged. Reading stops at the limit too; today a line can have any length.
- **Requests:** only capabilities that a setting needs and the server offers. `sasl` goes in its own `CAP REQ`, because the server accepts or refuses a request as a whole.
- **After login:** `CAP NEW` requests what is still missing. `CAP DEL` switches the feature off at once. `CAP LS 302` turns on `cap-notify` by itself.

### Phase B: accounts (large)

`account-tag`, `chghost` (small on its own) and the optional link between an FTP user and an IRC account. This phase decides who may run commands, so it has its own section below.

With `chghost`, a host change is handled like a nick change today: the session stays, the stored ident doesn't change.

### Phase C: the bot itself (small to medium)

- **Bot mode.** When the server sends `BOT=<letter>` in its 005 line, the bot sets that mode on itself. It replaces nothing: `nick.usermodes` still works. The [IRCv3 network table](https://ircv3.net/support/networks) lists Libera.Chat with bot mode.
- **SASL after an outage.** Servers must not offer `sasl` while services are away, and announce it with `CAP NEW` when they return ([SASL 3.2](https://ircv3.net/specs/extensions/sasl-3.2)). If it isn't logged in, the bot then logs in, with the same mechanism and TLS rules as at connect. The server may disconnect a client after failed logins, so the bot tries once per `CAP NEW`. A failure is logged, and `sasl.required` applies at the next connect.

## Linking an FTP user to an IRC account

### What the bot trusts

1. **Only the `account` tag, on the line that carries the command.** Not `+account` or `vendor/account`: tags with `+` come from other users and are untrusted. A line with two `account` tags counts as not logged in.
2. **Only when the server confirmed `account-tag`** on this connection and has not withdrawn it.
3. **Only over verified TLS:** `ssl.verify` on, or a pinned `ssl.fingerprint` (`TlsTrust.VERIFIED` or `PINNED`). Otherwise no account is trusted on that server, and the log shows an error.
4. **No tag means not logged in.** The specification forbids the tag for such users. `*` and an empty value are treated the same way.

This moves trust to the network: its operators and services decide who holds an account. That is similar to today, as the server also supplies `user@host`.

### Accounts belong to one network

`alice` on one network is not `alice` on another, and one bot can have servers of several networks in its list. So a link stores **bot name, network name and account**. The admin gives the network name per server (`server.N.account.network`). Without it no account is trusted on that server. The name the server announces itself is not used, because any server can claim any name.

The account is compared exactly, upper and lower case included. An account that is renamed no longer matches, and the user has to link again.

### Creating and removing a link

1. The user logs in on FTP, over TLS, and runs `SITE IRCACCOUNT [botname]`. The reply is a random code, valid once and for 10 minutes.
2. Logged in to their IRC account, the user sends `!ircaccount <code>` to the bot in private.
3. The bot stores the network and the account from that line, and logs the link as it does for idents.

No password goes over IRC, and a typing mistake can't give access to someone else's account. The code is masked in the logs, and wrong codes count in the same throttle as wrong passwords.

- One account belongs to one FTP user per bot and network; a second link is refused. An FTP user has one account per bot and network; a new link replaces the old one.
- `SITE IRCACCOUNT -remove` removes your own link. Siteops can remove those of others, like `unident.others`.
- `UNIDENT` also removes account links: someone who wants to be forgotten expects both to go.
- Links are a new key in the user file, empty for new users, like `IRCIDENT`.

### Together with the ident link

`server.N.account.link` has three values:

| Value | Who may run commands as the FTP user | Effect |
| --- | --- | --- |
| `off` (default) | matching ident | as today |
| `either` | matching ident **or** account | easier for users whose host changes. Not safer: the weaker of the two links decides |
| `both` | matching ident **and** account of the same FTP user | safer: a taken-over host or account alone is not enough |

- With `either`, if ident and account point to different FTP users, the command is refused and logged.
- With `both`, the bot recognises nobody on a server where it can't trust accounts (no `account-tag`, no verified TLS, no network name). The bot says so in the log at connect.
- An invalid value counts as `both`, so a typing mistake never opens access.
- Deleted and expired FTP users stay refused, as today.

### What happens when something changes

| Event | Result |
| --- | --- |
| Logout, or login to another account | The next line has no tag or another one, and the bot looks the user up again. The cache entry is tied to nick, `user@host` **and** account |
| Command waiting in the queue | The account is kept with the command when the line arrives. The link is checked again when it runs |
| Nick change | No effect on the account link. The ident link behaves as today |
| Account renamed | The link stops matching. Whoever takes the old name later matches it: see the next row |
| Account dropped and registered by someone else | **The new owner matches the link.** The tag only holds a name, and nothing in the specification tells two owners apart. `both` limits this, and so would an expiry of unused links (question 5) |
| Services down | We rely only on what the server sends. With a tag, the user is logged in. Without one, `either` falls back to the ident and `both` refuses. FTP is not affected |

### Blowfish and DH1080 keys

- A personal key is stored per FTP user and bot, and loaded once the user is known. An encrypted private message carries the tag outside the encrypted text, so the bot can find the user and the key first.
- A `DH1080` notice from a linked user replaces the stored key. With `either`, whoever holds the account can do that, as whoever matches the ident can today. With `both`, they need both.
- A key exchanged before logging in stays with the old cache entry. After a login the user needs a new exchange, or their stored key.
- An account doesn't replace encryption. `blowfish.enable` and `blowfish.unencrypted.punish` work as before, and a key is still no proof of identity.

## Configuration

irc.conf, per server:

```
# IRCv3 extensions beyond SASL. Default: [false]
#server.1.ircv3=true
# Name of the network, your choice. IRC accounts are linked for this name only.
#server.1.account.network=libera
# Who may run commands: off (ident only), either (ident or account), both. Needs ircv3=true and verified TLS.
# Default: [off]
#server.1.account.link=both
# Mark the bot as a bot when the server supports it. Default: [false]
#server.1.bot.mode=true
```

`ircv3=true` turns on `chghost`, the logging of `FAIL` and `WARN`, and the SASL login after an outage. If `account.link` is set without `ircv3=true`, the bot logs an error and treats the account as unknown.

## Upgrade / compatibility

- **Nothing set:** the bot sends the same lines as today, byte for byte. Without SASL it sends no `CAP` at all. A test pins this.
- **Server without `CAP`, or without an extension:** the bot logs in and works as today. The one exception is `account.link=both`, which the admin has to choose: nobody is recognised there (question 7).
- Stored idents and Blowfish keys keep their format.
- Plugins that extend the sitebot keep the same callbacks (`onMessage()`, `onPrivateMessage()`).

## Alternatives considered

| Alternative | Why not |
| --- | --- |
| Nothing beyond SASL | A fair choice, and the cheapest. The bot works today, and EFnet sites gain nothing here. Hosts that change stay a problem for users |
| Phases A and C only | No change to who may run commands. Good if B is seen as too risky |
| Move to a library such as PircBotX (proposed in #57) | Replaces the whole sitebot core, with its Blowfish, TLS and SASL work, for a few extensions |
| Ask services for the account (`WHOIS`, NickServ) | Slower, differs per network, and the user can change between the question and the answer |
| Wildcards in idents | Helps with changing hosts, but lets others on the same provider match |

## Test plan

On JDK 25, unit tests and test bed for each phase.

- **Parser:** the examples of the specification, bad escapes, duplicate keys, lines at and over the limits, tagged `PING`, and a set of recorded lines without tags that must give today's result.
- **Negotiation:** a scripted server with refusal, several `LS` lines, `NEW`, `DEL`, no `CAP` support and a timeout.
- **Accounts:** each row of the tables above, `+account`, tags without a confirmed capability, unverified TLS, two networks with the same account name, codes that are wrong, late or used twice.
- **Test bed:** a local IRC server with accounts and services, including a stop and restart of services, and one without IRCv3. Then a real channel on EFnet to confirm that nothing changed.

## Open questions

1. Do phase A (negotiation and tags)? **Recommendation: yes**, if 2 or 3 is a yes. Alone it brings little. **Answered by the maintainer (2026-12-24):** yes.
2. Do phase B (accounts)? **Recommendation: yes**, after A has been in a release. **Answered by the maintainer (2026-12-24):** yes, after A has been in a release.
3. Do phase C (bot mode, SASL login after an outage)? **Recommendation: yes.** **Answered by the maintainer (2026-12-24):** yes.
4. Which values should `account.link` offer besides `off`: `either`, `both` or all? **Recommendation: all**, with `both` as the documented choice. **Answered by the maintainer (2026-12-24):** all.
5. Should an account link expire when it is not used for 90 days? **Recommendation: yes.** **Answered by the maintainer (2026-12-24):** yes.
6. Link with a one-time code, or by typing the account name on FTP: code or name? **Recommendation: code.** **Answered by the maintainer (2026-12-24):** code.
7. Should `both` refuse everyone on a server without `account-tag`? **Recommendation: yes.** **Answered by the maintainer (2026-12-24):** yes.
8. Should `UNIDENT` also remove account links? **Recommendation: yes.** **Answered by the maintainer (2026-12-24):** yes.
