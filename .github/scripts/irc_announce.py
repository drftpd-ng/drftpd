#!/usr/bin/env python3
# This file is part of DrFTPD, Distributed FTP Daemon.
#
# DrFTPD is free software; you can redistribute it and/or
# modify it under the terms of the GNU General Public License
# as published by the Free Software Foundation; either version 2
# of the License, or (at your option) any later version.
#
# DrFTPD is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with DrFTPD; if not, write to the Free Software
# Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.

"""Announce a push or a release of this repository on IRC.

Run by .github/workflows/irc-announce.yml. It reads the event that GitHub stores in GITHUB_EVENT_PATH, joins the
channel, says a few lines and quits. It only uses the Python standard library and needs no secret.

    IRC_SERVERS   host:port of the servers to try, in this order, separated by spaces. Always with TLS
    IRC_CHANNEL   the channel
    IRC_NICK      the nick, a digit is added when it is in use

With --dry-run it prints the lines and does not connect. A problem with IRC is only a warning in the log of the
workflow: it says nothing about the code that was pushed.
"""
import json
import os
import re
import socket
import ssl
import sys
import time

MAX_LINES = 5             # lines about commits in one push
MAX_LENGTH = 300          # characters of a line
MAX_BYTES = 420           # bytes sent for a line, IRC servers cut a line at 512 with the name of the sender
LINE_DELAY = 2.0          # seconds between two lines, against "Excess Flood"
SERVER_TIMEOUT = 60       # seconds to get on a server and into the channel
MERGE = re.compile(r"Merge pull request #(\d+) from \S+")
REFUSED = {"403": "no such channel", "405": "too many channels", "437": "channel not available",
           "471": "channel is full", "473": "channel is invite only", "474": "banned from the channel",
           "475": "channel needs a key", "477": "channel needs a registered nick"}


class IrcError(Exception):
    pass


def clean(text, length=MAX_LENGTH):
    """One line of plain text: names and commit messages come from anybody who can get a change merged."""
    text = " ".join("".join(c if c.isprintable() else " " for c in str(text or "")).split())
    return text if len(text) <= length else text[:length - 3] + "..."


def describe(commit):
    """(is a merged pull request, text) for one commit of a push event."""
    lines = [line for line in commit.get("message", "").splitlines() if line.strip()] or ["(no message)"]
    merged = MERGE.match(lines[0])
    if merged:
        return True, "merged PR #%s: %s" % (merged.group(1), clean(lines[1] if len(lines) > 1 else lines[0], 200))
    author = commit.get("author") or {}
    return False, "%s %s: %s" % (commit.get("id", "")[:9], clean(author.get("username") or author.get("name"), 40),
                                 clean(lines[0], 200))


def push_lines(event):
    repo, ref = event["repository"]["name"], event.get("ref", "")
    if event.get("deleted") or not ref.startswith("refs/heads/"):
        return []
    # commits that are already on another branch were announced there
    commits = [describe(c) for c in event.get("commits", []) if c.get("distinct", True)]
    if not commits:
        return []
    prefix = "[%s/%s] " % (clean(repo, 40), clean(ref[len("refs/heads/"):], 60))
    # A merged pull request stands for its own commits. The event does not say which ones these are, so the number of
    # the commits that are not shown goes behind the link: there may be direct ones
    shown = [text for merged, text in commits if merged] or [text for _, text in commits]
    lines = [prefix + text for text in shown[-MAX_LINES:]]
    if len(shown) > MAX_LINES:
        lines.insert(0, prefix + "%d more before these:" % (len(shown) - MAX_LINES))
    if event.get("forced"):
        lines.insert(0, prefix + "history was rewritten (forced push)")
    others = len(commits) - len(shown)
    lines.append(prefix + clean(event.get("compare")) + (" (+%d other commits)" % others if others else ""))
    return lines


def release_lines(event):
    release = event["release"]
    kind = "pre-release" if release.get("prerelease") else "release"
    return ["[%s] new %s: %s" % (clean(event["repository"]["name"], 40), kind,
                                 clean(release.get("name") or release.get("tag_name"), 100)),
            clean(release.get("html_url"))]


def lines_for(name, event):
    if name == "push":
        return push_lines(event)
    if name == "release" and event.get("action") == "published":
        return release_lines(event)
    return []


class Irc:
    def __init__(self, host, port, tls=True):
        self.deadline = time.monotonic() + SERVER_TIMEOUT
        self.sock = socket.create_connection((host, port), timeout=15)
        if tls:
            # The certificates of EFnet servers can't be verified. Nothing secret is sent
            context = ssl.create_default_context()
            context.check_hostname = False
            context.verify_mode = ssl.CERT_NONE
            context.minimum_version = ssl.TLSVersion.TLSv1_2
            self.sock = context.wrap_socket(self.sock, server_hostname=host)
        self.buffer = b""
        self.pending = []

    def send(self, line):
        # clean() again: whatever happens above, one call is one line. Cut by bytes, not inside a character
        data = clean(line).encode("utf-8")[:MAX_BYTES].decode("utf-8", "ignore").encode("utf-8")
        self.sock.sendall(data + b"\r\n")

    def read(self, seconds):
        """The commands received in this time, as lists of words. PING is answered."""
        end = min(time.monotonic() + seconds, self.deadline)
        while True:
            while self.pending:
                words = self.pending.pop(0).decode("utf-8", "replace").strip().split(" ")
                if words[0] == "PING":
                    self.send("PONG " + " ".join(words[1:]))
                elif words[0] == "ERROR":
                    raise IrcError(clean(" ".join(words)))
                elif len(words) > 1:
                    yield words[1:]
            if time.monotonic() >= end:
                return
            self.sock.settimeout(max(0.1, end - time.monotonic()))
            try:
                data = self.sock.recv(4096)
            except (socket.timeout, ssl.SSLWantReadError):
                return
            if not data:
                raise IrcError("the server closed the connection")
            self.buffer += data
            *lines, self.buffer = self.buffer.split(b"\n")
            self.pending += lines

    def register(self, nick):
        tries = 0
        self.send("NICK " + nick)
        self.send("USER drftpd 0 * :DrFTPD commit announcer")
        for words in self.read(SERVER_TIMEOUT):
            if words[0] == "001":
                return
            if words[0] in ("433", "436", "437") and tries < 5:
                tries += 1
                self.send("NICK %s%d" % (nick[:8], tries))
        raise IrcError("no welcome from the server")

    def join(self, channel):
        self.send("JOIN " + channel)
        for words in self.read(SERVER_TIMEOUT):
            if words[0] == "366":
                return
            if words[0] in REFUSED:
                raise IrcError("%s: %s" % (channel, REFUSED[words[0]]))
        raise IrcError("could not join " + channel)

    def say(self, channel, lines):
        self.deadline = time.monotonic() + SERVER_TIMEOUT
        for line in lines:
            self.send("PRIVMSG %s :%s" % (channel, line))
            for words in self.read(LINE_DELAY):
                if words[0] == "404":
                    raise IrcError("not allowed to speak in " + channel)
        self.send("QUIT :done")

    def close(self):
        self.sock.close()


def announce(servers, channel, nick, lines, tls=True):
    """True when a server took the lines. The next server is only tried when nothing was said yet."""
    for server in servers:
        host, _, port = server.rpartition(":")
        irc = None
        try:
            irc = Irc(host, int(port), tls)
            irc.register(nick)
            irc.join(channel)
        except (OSError, ValueError, IrcError) as e:
            print("::warning::IRC server %s: %s" % (clean(server), clean(e)))
            if irc:
                irc.close()
            continue
        try:
            irc.say(channel, lines)
            print("announced on " + clean(server))
            return True
        except (OSError, IrcError) as e:
            print("::warning::IRC server %s: %s" % (clean(server), clean(e)))
            return False
        finally:
            irc.close()
    return False


def main():
    with open(os.environ["GITHUB_EVENT_PATH"], encoding="utf-8") as f:
        lines = lines_for(os.environ["GITHUB_EVENT_NAME"], json.load(f))
    for line in lines:
        print(line)
    if lines and "--dry-run" not in sys.argv[1:]:
        announce(os.environ["IRC_SERVERS"].split(), os.environ["IRC_CHANNEL"], os.environ["IRC_NICK"], lines)


if __name__ == "__main__":
    main()
