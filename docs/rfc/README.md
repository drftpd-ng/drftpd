# DrFTPD design RFCs

This directory holds design proposals ("RFCs") for changes that are large, touch several modules, or need decisions from the maintainers before code is written.

## Process

- Each RFC is one Markdown file named `NNNN-short-title.md`, numbered in the order they are proposed. Numbers are never reused.
- An RFC is proposed and discussed in a pull request. Comments on the PR are the discussion; the file is updated as decisions are taken.
- Each RFC starts with a **Status**:
  - **Draft**: open for discussion.
  - **Accepted**: the maintainers agreed on the design; implementation can follow in separate PRs.
  - **Rejected**: not pursued; the file is kept for the record, with the reason.
- An RFC links the GitHub issue it addresses and ends with numbered open questions for the maintainers.

Sections used so far: Summary (Status, Addresses, Scope), Motivation, Background (how the code works today), Proposal, Configuration, Upgrade / compatibility, Security considerations, Alternatives considered, Test plan, Open questions.

## Index

| RFC | Title | Issue | Status |
| --- | --- | --- | --- |
| [0001](0001-ipv6-phase1.md) | IPv6 support, phase 1 | [#19](https://github.com/drftpd-ng/drftpd/issues/19) | Draft |
| [0002](0002-imdb-lookup-without-nfo.md) | IMDB lookup from the release name, without an NFO | [#56](https://github.com/drftpd-ng/drftpd/issues/56) | Draft |
| [0003](0003-ftp-client-certificate-auth.md) | FTP client certificate authentication | [#136](https://github.com/drftpd-ng/drftpd/issues/136) | Draft |
| [0004](0004-srrdb-plugin.md) | srrDB plugin (building SRR files for releases) | [#137](https://github.com/drftpd-ng/drftpd/issues/137) | Draft |
| [0005](0005-sorted-symlink-views.md) | Sorted symlink views (genre, year, group, …) | [#67](https://github.com/drftpd-ng/drftpd/issues/67) | Draft |
| [0006](0006-pzs-ng-parity.md) | Feature parity with pzs-ng (gap analysis) | [#67](https://github.com/drftpd-ng/drftpd/issues/67) (related) | Draft |
| [0007](0007-epsv-address-extension.md) | Passive-mode transfers to slaves over IPv6 (EPSV ADDRESS); Internet-Draft in [`drafts/`](drafts/draft-mackay-ftp-pret-ipv6-00.txt) | [#19](https://github.com/drftpd-ng/drftpd/issues/19) | Draft |
| [0008](0008-bind-addresses-per-role.md) | Bind addresses per role for the master and the slaves | [#752](https://github.com/drftpd-ng/drftpd/issues/752) (builds on [#725](https://github.com/drftpd-ng/drftpd/pull/725)) | Draft (phase 1 in [#760](https://github.com/drftpd-ng/drftpd/pull/760), phase 2 in [#773](https://github.com/drftpd-ng/drftpd/pull/773), its default advertised address implemented, phase 3 implemented) |
| [0009](0009-operations-tooling.md) | Operations tooling: SITE DOCTOR, management API, event feed (instead of exec hooks), slow transfers, release stats, glftpd migration | [#747](https://github.com/drftpd-ng/drftpd/issues/747) | Draft |
| [0010](0010-signed-slave-update.md) | Signed slave updates, distributed by the master, with zero-touch provisioning | - | Draft |
| [0011](0011-release-rules-check.md) | Release rules check (scene rule sets per section) | [#746](https://github.com/drftpd-ng/drftpd/issues/746) | Draft (phase 1 implemented) |
| [0012](0012-ircv3-sitebot.md) | IRCv3 support in the sitebot | [#57](https://github.com/drftpd-ng/drftpd/issues/57) (related) | Draft |
