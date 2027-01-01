# Contributing to DrFTPD

Bug reports, ideas, documentation and code are all welcome.

## Bugs, ideas and questions

- Bugs and ideas: [open an issue](https://github.com/drftpd-ng/drftpd/issues/new/choose).
- Questions: #drftpd or #drftpd-devel on EFnet, see [README.md](README.md#support--bug-tracker).
- Security problems: report them privately, see [SECURITY.md](SECURITY.md). No public issue, pull request or IRC
  message before the fix is released.

## Which branch?

| Branch | Version | Java |
|---|---|---|
| `master` | 4.x, the current stable version | 17 |
| `5.0` | the next major version | 25 |

A fix that both versions need gets a pull request for each branch. For a larger feature, open an issue first or ask
on IRC, so that nobody does the work twice. Some larger designs have an RFC in `docs/rfc` on the `5.0` branch.

## Build and test

You need the JDK of the branch, Apache Maven and Git. See [README.md](README.md) for the setup of a development
environment.

```bash
mvn package
```

This builds everything and runs the unit tests. If you can, also try the change with a real master and slave: many
problems only show there.

## Pull requests

- One subject per pull request. Small ones are reviewed sooner.
- Say what changes for an existing site. Its config files and data must keep working. If an admin has to do
  something, write it in `UPGRADING.txt`.
- Add a test that fails without the change, where possible.
- New settings go into the `.dist` file with a comment and the default. Changes that admins should know about go
  into `MAJORCHANGES.txt`.
- Do not commit build output, own config files, or keys.

## License

DrFTPD 5.0 is licensed under the GNU GPL, version 3 or (at your option) any later version, see
[LICENSE.txt](LICENSE.txt). DrFTPD 4.x stays under version 2 or later. By contributing, you agree that your work is
released under the license of the branch it goes into.
