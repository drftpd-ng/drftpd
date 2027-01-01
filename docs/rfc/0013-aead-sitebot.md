# RFC: Authenticated encryption (AEAD) for the sitebot

2027-01-01

## Summary

Let the sitebot use ChaCha20-Poly1305 instead of Blowfish, per channel and per user, in the format of [ReefCrypt](https://github.com/samhan-io/ReefCrypt), a FiSH add-on for mIRC. Blowfish stays and remains the default.

- **Status:** Draft. Nothing is implemented.
- **Addresses:** no open issue.
- **Scope:** the `sitebot` plugin, `irc.conf`, one new command and the log masking. Master only. Target 5.1, 5.x only.
- **Disclosure:** the proposer of this RFC also works on ReefCrypt.

## Motivation

Blowfish as FiSH uses it hides text. It doesn't protect it:

- **The bot can't see that a line was changed.** Neither ECB nor CBC has an authentication tag.
- **The bot can't see that a line is old.** Nothing in a line says when it was made. An encrypted command that was recorded on the way, for example by an IRC server, still decrypts when it is delivered again.
- **Cut lines are only detected by guesswork.** `SiteBot.onMessage()` says so in a comment: a cut on a block boundary is not seen.

With AEAD, a changed or cut line doesn't open, and a repeated line is refused. This matters for a bot more than for people, because the bot runs commands.

It has a price: **everyone in an AEAD channel needs a client that knows the format.** Today that is mIRC with ReefCrypt. A script for WeeChat or HexChat is on ReefCrypt's roadmap, not released. Sites with other clients should stay on CBC.

## Background

### How the bot works today

- `BlowfishManager` holds one key and encrypts with `cbc` or `ecb`. **Any `blowmode` other than `cbc`, a typing mistake included, silently means ECB.**
- `SiteBot.joinChannels()` and `onInvite()` create the cipher of a channel from `channel.N.blowkey` and `channel.N.blowmode`. They run again after a reconnect and make a new cipher.
- `onMessage()` and `onPrivateMessage()` read lines that start with `+OK ` or `mcps `. Everything else counts as unencrypted: it is ignored, and the sender is punished if `blowfish.unencrypted.punish` is on.
- `OutputWriter` splits long text so that each encrypted line fits, and sends nothing if encryption fails.
- A user's key is set with `SITE SETBLOWFISH` or with a DH1080 exchange, and stored per bot in the user file as `bot|key|mode`. A later DH1080 exchange replaces it.
- `SITE BLOWFISH` shows the channel keys to users who may have them. `LogMasker` and `OutputThread` keep keys out of the logs.
- The bot ignores actions (`/me`) and all notices except DH1080. Nothing in the source tree calls `setTopic()`.

### The format

ReefCrypt publishes its formats with test vectors: [messages](https://github.com/samhan-io/ReefCrypt/blob/master/docs/fish-aead-v1.md), [key exchange with X25519](https://github.com/samhan-io/ReefCrypt/blob/master/docs/fish-aead-keyx-v1.md) and [with X25519 and ML-KEM-768](https://github.com/samhan-io/ReefCrypt/blob/master/docs/fish-aead-keyx-v2.md). In short:

```text
"+FISH-AEAD1 " || base64url(session ID (16) || time (6) || counter (8) || ciphertext || tag (16))
```

- The key is 32 random bytes, written as 64 hex characters. Every channel and every private conversation has its own.
- Each start of a program makes a new session ID. The traffic key comes from the conversation key and the session ID with HKDF-SHA-256. The counter is the nonce.
- A receiver refuses lines more than 10 minutes away from its own clock, counters it has already seen, and its own lines sent back to it.

### What we checked

On 2027-01-01, a small Java program written from these documents reproduced the published vectors with **JDK 25 alone, no library added**: message, action, notice, topic and key share frames, and the values of both key exchanges. 26 of 26 checks passed on 25.0.0 and on 25.0.5. Each single bit changed in the message vector was refused. Sealing a 200 byte line took about 3 microseconds.

Not checked yet: an exchange of lines with a running ReefCrypt.

## Proposal

Each phase is its own PR. B needs A, and C needs B. A is useful alone.

### Phase A: messages, with keys set by hand (medium)

**Channels.** `channel.N.blowmode=aead` with a `blowkey` of 64 hex characters.

**Private messages.** `SITE SETBLOWFISH aead:<64 hex characters>`, like `cbc:` today. An `aead:` key is accepted only on FTP, over TLS. The command also works on IRC, where `ServiceCommand.isSecure()` only checks that Blowfish is on, so an AEAD key would be sent in a Blowfish line. Blowfish keys can still be set there.

**Mistakes never lead to weaker encryption.** With `blowfish.enable=true`:

| Setting | Result |
| --- | --- |
| Unknown `blowmode` | The bot logs an error and doesn't join that channel. Today: ECB |
| `aead` with a key that isn't 64 hex characters, or is all zero | The same |
| The same AEAD key for two channels | The same, for the second one. A line of one channel could otherwise be delivered in the other |
| `aead` with a key that starts with `cbc:` | The same. Today `cbc:` wins over `blowmode`, which stays so for `ecb` |
| `SITE SETBLOWFISH` with an AEAD key that a channel of the bot or another user already has | The command is refused and nothing is stored |

`SITE RELOAD` finds the bot already in its channels. A channel that is refused then loses its old key at once, and the bot leaves it. Otherwise announces would go on with the old settings.

The other channels are still joined. Today the bot stops at the first channel without a key and doesn't join those after it. That changes too.

**Receiving.**

- In an AEAD conversation only `+FISH-AEAD1` lines are read. `+OK` lines are dropped, whatever `blowfish.ecb.fallback` says.
- The checks are those of the specification: time, own session, tag, then a window of 64 counters per session and at most 256 sessions per key.
- The frame must be the whole text. Blowfish lines may have a time added by a bouncer after them, AEAD lines may not.
- A line that doesn't open is never punished: a wrong clock is not an offence. In a Blowfish channel, an AEAD line is dropped without punishment as well.
- Unencrypted text is treated as today, `blowfish.unencrypted.punish` included.
- An action stays ignored. Inside a frame it starts with a marker, which the bot recognises.

**Replay protection has to survive more than a line.** Sessions, counters and windows are kept per key for as long as the master runs, and outlive reconnects and `SITE RELOAD`. After a restart they are gone, so the bot also refuses lines that were sealed before it started. A user whose clock is a few minutes slow is then ignored for those minutes after a restart.

**Sending.** All parts of a long text are sealed before the first one is sent. If sealing fails, nothing is sent.

**Less text fits in a line.** For a 12 character channel and a bot whose `nick!user@host` has 60 bytes:

| Mode | Bytes of text per line |
| --- | --- |
| CBC | 304 |
| ECB | 280 |
| AEAD, real length of the bot's prefix | 264 |
| AEAD, 128 bytes reserved for the prefix as in the specification | 213 |

We propose the real length, as `OutputWriter` does for Blowfish: the bot knows its own prefix. Receivers can't tell the difference (question 4).

**DH1080 never replaces an AEAD key.** Otherwise anyone who matches the user's ident could move the conversation back to Blowfish. To go back, the user sets a Blowfish key with `SITE SETBLOWFISH`.

**Keys stay out of the logs.** `OutputThread` masks the key lines of `SITE BLOWFISH` only for `ecb` and `cbc`, and has to learn `aead`.

### Phase B: key exchange (large)

Users get a private key without copying 64 characters.

1. The user types `/FiSH.aeadkeyx <bot>` in mIRC. The bot answers, with ML-KEM-768 when the client offers it. Only users linked to an FTP user get an answer.
2. mIRC shows a code of 12 digits.
3. The user types `SITE IRCKEY confirm <code>` on FTP, over TLS. If it is the code of the bot's key, the key is stored for that user. Until then the bot doesn't use it, and it is dropped after 10 minutes.

`SITE IRCKEY` is refused on IRC, because a code confirmed there would take the same way as the exchange.

**This settles the weak point of any exchange over IRC.** Somebody in the middle, such as the server, can run one exchange with each side. The two codes then differ, and people are asked to compare them by voice. Here the user is already logged in over a second, encrypted connection, and the master compares.

- The exchange counts in the limits that DH1080 requests have today, before any key is computed.
- The hybrid exchange sends six lines from each side, 2 seconds apart, and takes about 25 seconds. These lines must not hold up announces. At most two run at once, as the specification says.
- `SITE IRCKEY` without arguments shows the mode and the code of the user's key, never the key.
- Wrong codes are limited like wrong passwords.

### Phase C: channel keys from the bot (medium)

`SITE IRCKEY send <#channel>` offers the key of a channel to the user on IRC, in a `+FISH-AEAD1K` notice. The bot does this only if:

- the user may have the key (`channel.N.perms`, as for `SITE BLOWFISH`),
- their private key was confirmed in phase B, and they are on IRC with the same `nick!user@host` as then.

ReefCrypt asks the user before it stores the key, and needs the code confirmed on its side too. The bot never accepts a channel key from anyone.

Topics and notices get no AEAD support, because the bot doesn't use them.

## Configuration

irc.conf:

```
# cbc, ecb or aead. aead needs a blowkey of 64 hexadecimal characters, different for each
# channel (make one with: openssl rand -hex 32), and a client with AEAD support for everyone
# in the channel. A mode that is not known is refused, the bot does not join the channel.
#channel.1.blowmode=aead
# Answer AEAD key exchanges from linked users (phase B). Default: [false]
#aead.keyx.enable=true
```

`blowfish.enable` keeps its name and turns encryption on for all modes.

## Upgrade / compatibility

- **Nothing changed in irc.conf:** Blowfish channels, stored keys and DH1080 work as today, and the bot sends the same lines.
- **Exceptions:** a channel with an unknown `blowmode` is no longer joined, a channel without a key no longer stops the ones after it, and an AEAD line in a Blowfish channel is no longer punished. The first two only concern a broken configuration. All three go into `UPGRADING.txt`.
- **Going back to an older version:** set `blowmode` and the keys back first. An older version takes `aead` in irc.conf as ECB, and may replace a user's AEAD key with a DH1080 key.
- **Changing a channel to AEAD** affects everyone in it at once. Clients without AEAD show the lines as unreadable text.

## Security considerations

- **A channel key is not a login.** Everyone who has it can write under any nick. Who may run a command is decided by the ident, as today, and the IRC server supplies that.
- **The server can still drop or delay lines**, up to 10 minutes unnoticed.
- **No forward secrecy.** Whoever gets a key can read all recorded lines made with it. AEAD keys are stored like Blowfish keys: in irc.conf and in the user files.
- **The clock matters.** A bot whose clock is wrong by more than 10 minutes reads nothing, and nobody can read it. It logs this, at most once a minute.
- **ML-KEM protects recorded exchanges** against a later quantum computer, and only the exchange. It changes nothing for keys set by hand.
- **The format is young.** It was first released in December 2026, by one project. Its building blocks are standards, but we know of no independent review of the whole (question 2).

## Alternatives considered

| Alternative | Why not |
| --- | --- |
| Stay on CBC | A fair choice, and the cheapest. Only the unknown `blowmode` would be worth fixing on its own |
| A format of our own | No client would read it |
| Add a tag to the Blowfish lines | Also needs new clients, and keeps an old cipher |
| OTR or OMEMO | Made for conversations between people. OTR has no channels, and OMEMO belongs to XMPP |
| TLS to the IRC server only | Protects the way to the server. The server and everyone else in the channel still see the text |
| ReefCrypt's own code | C++ for mIRC. The Java code is written from the published documents only |

## Test plan

On JDK 25, unit tests and test bed for each phase.

- **Vectors:** all published ones, as in the check above.
- **Frames:** changed, cut, too short, wrong alphabet, wrong key, text after the frame, too old, too new, repeated, out of order, own line sent back.
- **State:** the same line again after a reconnect, after `SITE RELOAD` and after a restart. A 257th session.
- **Settings:** each row of the table of mistakes, and no line in a weaker mode or in plain text in any of them, at the start and after `SITE RELOAD`.
- **Keys:** DH1080 from a user with an AEAD key, a wrong, late and repeated code, a user who isn't linked. `aead:` keys and `SITE IRCKEY` sent over IRC or FTP without TLS. No key in any log file, with debug on.
- **Lines:** lengths at the limit with UTF-8 text, short and long host names.
- **Old behaviour:** the existing Blowfish and DH1080 tests, unchanged.
- **Real client:** mIRC with ReefCrypt in a real channel on EFnet: announces, commands in the channel and in private, and a CBC channel next to it.

## Open questions

1. Do we want AEAD in the sitebot? **Recommendation: yes**, as an option, with CBC as the default.
2. Use ReefCrypt's format, or wait until a second client has it? **Recommendation: use it for phase A.** It is one class behind a setting that is off.
3. Which version: 5.0 or 5.1? **Recommendation: 5.1.** 5.0 should not wait for it.
4. Measure the room in a line with the bot's real prefix, or with the 128 bytes of the specification? **Recommendation: the real prefix**, as for Blowfish.
5. Refuse lines sealed before the bot started? **Recommendation: yes.**
6. Do phase B (key exchange)? **Recommendation: yes**, after A has been in a release.
7. Must a user confirm the code on FTP before the key is used? **Recommendation: yes.** Without it, the exchange doesn't protect against the server.
8. Do phase C (channel keys from the bot)? **Recommendation: decide after B.** `SITE BLOWFISH` already shows the keys over TLS.
9. Fix the unknown `blowmode` in 5.0 already, as a small change of its own? **Recommendation: yes.**
