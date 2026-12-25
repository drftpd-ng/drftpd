<!-- Security fix? Do not open a public pull request, see SECURITY.md. -->

## What and why

<!-- What changes for a site, and which issue it solves (#123). -->

## Tests

<!-- What you ran: mvn package, unit tests, a real master and slave. With which Java version? -->

## Compatibility

<!-- What an existing site notices after the update: config files, commands, replies, stored data. "Nothing" is a good answer. -->

## Checklist

- [ ] The base branch is right: `master` for 4.x (Java 17), `5.0` for the next major version (Java 25)
- [ ] `mvn package` passes, with a test for the change where possible
- [ ] New settings are in the `.dist` file, with their default
- [ ] README.md, MAJORCHANGES.txt and UPGRADING.txt are updated where needed
