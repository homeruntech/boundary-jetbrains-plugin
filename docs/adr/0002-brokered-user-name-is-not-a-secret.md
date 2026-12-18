# The brokered user name is not a secret; the password and the token are

The brokered password and the session authorization token never reach disk, the IDE password store, an IDE log, a
notification or an exception message. The brokered user name is not treated as a secret: it may appear in the IDE's
own connection errors and logs.

The plugin cannot keep the user name out of them. SQL Server's login failure (error 18456) names the user, and
Database Tools sends that failure to its `connectionFailed` listeners before any interceptor callback runs, so no
provider hook comes early enough to hide it (measured in the spike, design section 6). The alternative was an
anti-goal the plugin could not meet. A user name alone opens nothing: it needs the session's password and the
network path that only a Boundary session provides, and both end with the session.

Accepted 2026-12-17 by Deniz İrgin.

## Consequences

- Tests use sentinel values for the password and the authorization token and check that neither appears in
  exceptions, `toString()`, notifications, logs, persisted data source properties or the routed URL. The user name has
  no such test.
- The plugin's own messages and logs still carry ids and categories only, not the CLI's raw output, so the user name
  appears only where the database or the IDE puts it.
- A reviewer who finds a brokered user name in an IDE log should not report it as a leak; a password or a token in
  the same place is one.
