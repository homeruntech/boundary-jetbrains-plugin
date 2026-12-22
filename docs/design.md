# Boundary authentication for JetBrains Database Tools: design

Date: 2026-12-17. Owner: Deniz İrgin. Status: approved by the owner on 2026-12-17; revised at Checkpoint A on
2026-12-17 and 2026-12-18 with the spike's answers (section 6) and three rounds of an independent plan review
(section 10).

## 1. Intent

Organizations that put their databases behind HashiCorp Boundary replace static database users with brokered
credentials: a developer authorizes a session on a Boundary target, runs a local proxy, and receives credentials
that Boundary brokers for that session. Services can automate this flow (for example an application host that
starts its own proxy). JetBrains IDEs have no equivalent: a developer has to run `boundary connect` by hand and
paste a password that changes every session.

This plugin gives every JetBrains IDE with Database Tools the same flow: pick a target, press Connect, work. The team uses Rider, GoLand and DataGrip on Windows, macOS and Linux, so one plugin covers all of
them.

## 2. Goals, non-goals, anti-goals

Goals:

- G1. A developer can see the Boundary targets their Boundary user may connect to, and create a data source for one
  of them in a few clicks, without copying a target id.
- G2. Connecting a data source authorizes a Boundary session, starts the proxy, and supplies the brokered
  credentials. Disconnecting, or closing the IDE, cancels the session.
- G3. Works with the Boundary CLI and with Boundary Desktop from the first release. A developer who has either one
  installed needs nothing else.
- G4. Works on Windows, macOS and Linux, in DataGrip, Rider and GoLand (and any other IDE that bundles Database
  Tools).
- G5. SQL Server in the first release (1.0), with every SQL Server driver Database Tools offers: Microsoft's JDBC
  driver, JetBrains' .NET driver (Rider's default) and jTDS (owner's decision, 2026-12-18). Amazon DocumentDB in 1.1, when a Boundary
  target exists for it (decided by the owner on 2026-12-17). PostgreSQL and Redis follow; the design makes each of
  them one more entry in the driver profile table (5.6), not new machinery.
- G6. Generic code: no organization's target ids, addresses, names or scopes are compiled into the plugin.
  Each developer selects a controller and targets at runtime.

Non-goals:

- N1. Implementing Boundary's worker proxy protocol or authentication methods in the JVM. The plugin drives the
  Boundary CLI (section 4 rejects approach C; ADR 0001).
- N2. Boundary targets of other kinds (SSH, RDP, HTTP, Kubernetes) and credential injection.
- N3. Managing Boundary itself: targets, credential libraries, roles, aliases.
- N4. Vault access outside Boundary.
- N5. JetBrains Remote Development (Gateway) and remote dev hosts in the first release: there Database Tools run on
  the remote host. The plugin detects them and says that they are not supported yet (anti-goal A5), instead of
  running the CLI on the wrong machine. An IDE running inside WSL (WSLg) is a Linux IDE and is supported; a Windows
  IDE with a project in WSL runs Database Tools on Windows and is supported.
- N6. Password and LDAP sign-in in the first release (password methods usually serve service accounts),
  and Linux machines with no OS credential store for the CLI: the plugin reports them as not supported yet, with
  the reason.
- N7. (Withdrawn on 2026-12-18: the owner decided that 1.0 supports every SQL Server driver Database Tools offers.
  jTDS is supported without weakening its TLS setting; see 5.6.)

Anti-goals (the plugin fails its purpose if it does these, even when it otherwise works):

- A1. A brokered password or a session authorization token reaches disk, the IDE password store, an IDE log, a
  notification, or an exception message. The brokered user name is not covered: SQL Server puts it in its login
  failure text, which the IDE receives and logs before any plugin callback (section 6, B5). The owner decided on
  2026-12-17 that the user name is not a secret, provided that the password and the token never leak.
- A2. A connection silently bypasses the proxy (for example a MongoDB driver that discovers replica set members and
  connects to their real addresses, or a SQL Server driver property that overrides the rewritten host).
- A3. A Boundary session stays open after the developer disconnected or closed the IDE normally.
- A4. The plugin interferes with other Boundary users on the same machine: another tool's proxy on its fixed port,
  Boundary Desktop sessions, or a second IDE.
- A5. The developer sees a failure without its cause and its repair.

## 3. Facts and constraints

Measured on 2026-12-17 unless a source is named.

- Database Tools API (Rider 2026.3, build RD-263.7307.258, and IntelliJ IDEA 2026.2.5, read with `javap`; behavior
  measured with the spike, section 6):
  - Extension point `com.intellij.database.connectionInterceptor`, marked Experimental in the
    [extension point list](https://plugins.jetbrains.com/docs/intellij/data-grip-extension-point-list.html).
  - `DatabaseAuthProvider extends DatabaseConnectionInterceptor` with `getId`, `getDisplayName`,
    `getAuthParams(DatabaseConnectionConfig)`, `createWidget(...)`, `getApplicability(...)`. The default
    `isApplicable` returns false, and an inapplicable provider is skipped before interception: a provider must
    override `getApplicability`.
  - `DatabaseConnectionInterceptor` has `suspend interceptConnection(ProtoConnection, Boolean): Boolean`,
    `suspend handleConnectionFailure(ProtoConnection, Throwable, Boolean, Int): Boolean`,
    `suspend handleNullConnection(...)` and `suspend handleConnected(DatabaseConnectionCore, ProtoConnection)`.
    `interceptConnection` must return true to stay in the list of interceptors that get the later callbacks.
  - `ProtoConnection` exposes `getUrl()`/`setUrl(String)`, `getConnectionProperties()`, `getConnectionPoint()`,
    `getCredentials()` and more. The interceptor redirects the JDBC URL to the local proxy and sets
    `user`/`password` in the connection properties; the data source's own authentication does not interfere.
  - `interceptConnection` runs once for every new JDBC connection, so every console of a data source reaches the
    provider.
  - When `handleConnectionFailure` returns true, Database Tools retries with the **same** `ProtoConnection` and does
    not call `interceptConnection` again. Its `attempt` argument is 0 on the first failure.
  - On a failure, `DatabaseConnectionManager.Listener.connectionFailed` receives the exception before
    `handleConnectionFailure` runs.
  - When `handleConnectionFailure` returns false on the second failure, the driver's exception reaches the caller;
    `interceptConnection` is not called again, and the driver was called twice. When it throws instead, the thrown
    exception reaches the caller in place of the driver's, and `connectionFailed` sees only the driver's
    exceptions. No credential prompt appeared in the headless test, with or without `setAskPassword(false)`; the
    IDE's own credential handler exists on this path (`handleCredentialsFailure`), so the GUI is checked by hand.
  - After a JDBC connection opens, Database Tools prepares it (metadata, time zone, the data source's
    initialization script). When preparation fails, `handleConnected` has already run, the connection is closed,
    and **no** `connectionChanged` event is sent, neither `added = true` nor `added = false`.
  - There is no disconnect callback on the interceptor. `DatabaseConnectionManager.Listener.connectionChanged(
    connection, added = false)` marks a closed connection.
  - The IDE hands the URL and the connection properties to the JDBC driver, which runs in a separate process,
    through its `RemoteDriver` interface. Database Tools logs a rewritten URL.
  - `DatabaseConnectionManager.build(project, dataSource).createBlockingNonCancellable()` opens a connection from a
    platform test, without the GUI.
- Microsoft JDBC driver: connection properties override the same settings in the URL (`serverName`, `portNumber`,
  `instanceName`, `failoverPartner` and their aliases;
  [SQLServerDriver.java](https://github.com/microsoft/mssql-jdbc/blob/main/src/main/java/com/microsoft/sqlserver/jdbc/SQLServerDriver.java)).
  SQL Server's login failure (error 18456) names the user: `Login failed for user '<name>'`.
- Reference implementation: premium-minds/datagrip-vault-plugin (Apache-2.0) registers
  `VaultDatabaseAuthProvider` on `connectionInterceptor`, overrides `getApplicability`, and sets only `user` and
  `password`. It builds with IntelliJ Platform Gradle Plugin 2.x and `bundledPlugins("com.intellij.database")`.
- Boundary CLI (`boundary` 0.21.3 from winget; `boundary` 1.2.0+ent bundled with Boundary Desktop 2.7.1):
  - `boundary targets authorize-session -id <id> -format json` returns `item.session_id`,
    `item.authorization_token`, `item.expiration`, `item.connection_limit` and
    `item.credentials[0].credential.{username,password}`.
  - `boundary connect -listen-addr 127.0.0.1 -listen-port 0 -format json`, with the token in
    `BOUNDARY_CONNECT_AUTHZ_TOKEN`, binds a free port itself and prints one JSON line when it listens, with
    `address`, `port`, `protocol`, `session_id`, `expiration` and `connection_limit`. It prints no credentials.
  - Every TCP connection that the proxy accepts uses one of the session's connections, also a readiness probe that
    sends nothing. The session's `connection_limit` counts connections over the session's life, not open ones;
    when none are left the proxy closes its listener
    ([proxy.go](https://github.com/hashicorp/boundary/blob/v0.21.3/api/proxy/proxy.go)).
  - `boundary sessions cancel -id <id>` ends a session; `boundary sessions read -id <id>` shows its status.
  - The CLI keeps its auth token in the OS credential store (Windows Credential Manager, macOS Keychain; on Linux
    the `auto` keyring type means `pass`), under one token name (`default`) whatever the controller: a call to
    another controller sends the same token there. `boundary authenticate ... -format json` prints the token and skips
    the credential store, and a failed store can print the token while the command still succeeds
    ([authenticate/funcs.go](https://github.com/hashicorp/boundary/blob/v0.21.3/internal/cmd/commands/authenticate/funcs.go)).
  - An inherited `BOUNDARY_TOKEN` takes precedence over the credential store, and `BOUNDARY_CONNECT_EXEC` makes
    `connect` start another program with the inherited environment. A child process inherits the IDE's
    environment unless the plugin clears it.
  - Diagnostics go to stderr, results to stdout. A CLI error exits with code 2.
  - CLI 0.19.5, 0.20.3 and 0.21.3 all ran `targets list`, `authorize-session`, `connect` with the token in the
    environment, and `sessions cancel` against a real controller (checksums verified); 0.19.5 also ran
    `scopes list`. OIDC sign-in was tested with 0.21.3 and 1.2.0+ent only.
  - There is no `connect` helper for SQL Server
    ([connect helpers](https://developer.hashicorp.com/boundary/docs/targets/connections/connect-helpers)).
- Boundary Desktop 2.7.1: the Windows release is a zip (no installer, no fixed install path) that carries the CLI at
  `resources\cli\boundary.exe`. The zip stores paths with backslashes; an extractor that does not treat them as
  separators produces a flat, broken install (seen on the owner's machine). macOS ships a `.dmg`/`.zip`
  (`Boundary.app`), Linux a `.deb`/`.zip`.
- Boundary Desktop 2.7.1 on Windows keeps its settings in `%APPDATA%\Boundary\config.json`, with the controller
  address under `clusterUrl`. Its sign-in is not shared with the CLI: after `boundary logout`, with Desktop still
  signed in, both the stand-alone CLI and Desktop's bundled CLI had no token. Desktop's client cache daemon serves
  the tokens of both clients.
- A CLI with no token does not fail with `Unauthenticated` on `targets list`: it prints `No saved credential found,
  continuing without` and `no token found`, then the controller answers `PermissionDenied` (403) for the anonymous
  user. Sign-in state therefore cannot be read from the error kind or the exit code alone.
- The SQL Server targets used in the spikes: type `tcp`, default port 1433, no session connection limit
  (`session_connection_limit = -1`), credentials brokered from a Vault credential library. Whether brokered
  credentials are revoked when the session ends was not verified.
- A controller can have more than one primary OIDC auth method (one in the global scope, one in an organization
  scope), possibly with the same display name. Targets the developer cannot read are invisible, so their limits
  are unknown to the plugin.
- A developer may cancel their own session: `sessions cancel` returns status `canceling`.
- SQL Server's certificate names the real server, not `127.0.0.1`, so the proxied connection needs
  `trustServerCertificate=true` (the usual setting for a local proxy).
- DocumentDB and MongoDB: a replica-set connection (`replicaSet=...`) through a single local proxy would discover
  members by their real names and bypass the proxy (anti-goal A2).
- The Boundary controller address comes from `BOUNDARY_ADDR` for the CLI. An IDE started from the macOS Dock or a
  Linux desktop launcher may not see the shell's environment.
- JetBrains Marketplace: the first upload of a plugin is always manual, and a plugin can be made hidden only during
  that upload ([publishing](https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html),
  [hidden plugins](https://plugins.jetbrains.com/docs/marketplace/hidden-plugin.html)). The Gradle plugin's `hidden`
  switch applies to updates.

## 4. Approaches

- A. Fork premium-minds/datagrip-vault-plugin. Gives a working `plugin.xml`, an auth provider and a settings
  widget, which is a small part of this plugin; the proxy, target browser, sign-in and client discovery are new
  either way. Carries a Java, Vault-shaped code base and fork history into a future open source release.
- B. A new Kotlin plugin from the
  [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template), with the
  Vault plugin as a read-only reference. Modern build, CI with the Plugin Verifier on three operating systems,
  release workflow, clean licensing.
- C. No CLI: talk to the Boundary API and the worker proxy protocol from the JVM. No client install needed, but it
  reimplements a security-sensitive protocol that HashiCorp may change, and Boundary Desktop already carries the
  CLI, so the gain is small.

Picked: B. The owner chose it on 2026-12-17, with one amendment from the owner: the Vault plugin sits in
`external/datagrip-vault-plugin` as a git submodule while the work needs it, and is removed afterwards.

## 5. Design

### 5.1 Repository and distribution

- Repository `homeruntech/boundary-jetbrains-plugin`. The owner decided on 2026-12-17 to start private and
  keep the code generic. On 2026-12-18, Deniz İrgin approved preparing an open-source distribution under
  Homerun Technologies with a new history starting at the 1.0.0 source tree.
- Plugin id `com.homeruntech.boundary`, display name "Boundary for Database Tools" (owner's decision, 2026-12-17;
  the id cannot change after the first Marketplace upload).
- License: Apache-2.0, in `LICENSE` (owner's decision, 2026-12-17). Material
  kept from the plugin template carries the template's attribution in a `NOTICE` file from the start.
- Every dependency must have a license compatible with open source distribution.
- Distribution: a hidden JetBrains Marketplace plugin under a `homeruntech` vendor organization (owner's decision,
  2026-12-17, over a self-hosted `updatePlugins.xml`). CI builds and signs every release. The owner uploads the
  first signed release by hand and selects Hidden in that upload; CI uploads the later releases with a Marketplace
  token. Each upload passes JetBrains' review. The owner made the listing public on
  2026-12-22, after the source was published and JetBrains approved 1.0.0; this cannot be undone. Updates do not
  request a separate version-level hold.

### 5.2 Boundary client discovery

The plugin needs one `boundary` executable. It resolves it in this order and uses the first that exists and runs
`boundary version`:

1. The path in the plugin settings.
2. `PATH`, as the IDE process sees it.
3. Known CLI install locations per operating system (for example `/opt/homebrew/bin`, `/usr/local/bin`,
   `/usr/bin`, `~/.local/bin`, the winget links folder, scoop and Chocolatey shims).
4. Boundary Desktop's bundled CLI: `resources/cli/boundary[.exe]` next to a running `boundary-desktop` process,
   and under known Desktop locations (for example `/Applications/Boundary.app/Contents/Resources/cli/boundary` and
   the same under `~/Applications`, `%LOCALAPPDATA%\Programs\Boundary Desktop`, `%ProgramFiles%\Boundary`).
   Before running a version probe, the plugin resolves links and checks that the Desktop CLI is in a known
   install location or is owned by the current user.

When none is found, the tool window and the settings page say so and offer "Choose the boundary executable…" and
links to the install pages of the CLI and of Desktop. The settings page shows which executable is in use, its
version and where it was found.

The minimum client version is 0.19.5, the lowest version tested (section 6, Q6). Older versions are not known to
fail; they are untested.

### 5.3 Controller address and sign-in

- The default controller address comes from the plugin settings, else from `BOUNDARY_ADDR` of the IDE process,
  else from Boundary Desktop's `config.json` (`clusterUrl`) in Desktop's user data folder, when that file exists
  (owner's decision, 2026-12-17): `%APPDATA%\Boundary` on Windows (measured), `~/Library/Application
  Support/Boundary` on macOS and `~/.config/Boundary` on Linux (Electron's user data folders; confirmed in
  acceptance). A data source made by the plugin stores the controller address it was made with; a session is
  always cancelled against the controller and the client that opened it.
- The CLI sends the developer's one sign-in to whatever controller a call names (section 3). So in 1.0 a data
  source's stored controller must equal the default controller above (after normalizing a trailing slash);
  otherwise the connection is refused with a repair, and no CLI call is made. This also stops a project file from
  pointing a data source at a controller the developer never chose. Several controllers at once are later work.
- Every CLI call gets the address through `BOUNDARY_ADDR`, in an environment the plugin builds per command: it
  removes every inherited variable whose name starts with `BOUNDARY_` (compared without case, as Windows does),
  except `BOUNDARY_KEYRING_TYPE`; sets `BOUNDARY_ADDR`; and sets `BOUNDARY_CONNECT_AUTHZ_TOKEN` only for the proxy
  process.
- The plugin never reads, stores or passes the Boundary auth token itself. Every call relies on the CLI's own token
  in the OS credential store, under the CLI's default token name, so a sign-in in a terminal, in the plugin or for
  another tool serves all of them (same user, same controller).
- A CLI result carries two separate facts: whether the command succeeded, and whether the client was signed in.
  The client is signed out when a call fails with `Unauthenticated`, or when its stderr carries the no-token
  diagnostics (section 3), also when the command itself succeeded (an anonymous listing can succeed). The tool
  window then shows "Sign in".
- On Automatic (an empty auth method setting), the plugin lists methods with
  `boundary auth-methods list -recursive -format json`. It chooses the single primary OIDC method in an
  organization scope, or, if there is no organization primary OIDC method, the single global primary OIDC
  method. If there is no unique choice, the plugin asks the developer to select a method in Settings; if
  there are no OIDC methods, it reports that only OIDC sign-in is supported. The rule changed on 2026-12-18
  after sign-in on a controller with two primary OIDC methods of the same name used the global method, whose
  identities had no grants.
- Sign-in always passes the chosen or explicitly configured ID to
  `boundary authenticate oidc -format table -auth-method-id <id>` in a background process, which opens the
  browser. The plugin discards the process's output except for known diagnostic markers, and refuses an invalid
  or non-OIDC configured ID without running the client. When `authenticate` exits successfully, the plugin runs
  `scopes list`. Sign-in succeeds only if the listing succeeds and its stderr has no no-token diagnostics.
- Boundary Desktop's sign-in is not visible to the CLI (measured on Windows, section 3), so a Desktop user signs in
  once more through the plugin, which runs Desktop's bundled CLI. Nothing else is installed.
- No CLI process starts in an unsupported environment (N5): the check runs before every launch, including the
  version probe of discovery.

### 5.4 Target browser (tool window "Boundary")

- Lists `boundary targets list -recursive -format json`, grouped by scope (organization, then project). Each row
  shows the target name, description, type and default port. Only `tcp` targets whose `authorized_actions` include
  `authorize-session` are offered for data sources; when the response has no `authorized_actions`, targets are
  offered and the controller decides at connect.
- Refresh on open, on demand, and after sign-in. Listing runs off the UI thread.
- "Create data source" on a target opens a small dialog, prefilled and editable:
  - Driver: Microsoft SQL Server for default port 1433, through the driver profiles (5.6); the developer can change
    it to another supported profile.
  - Name: the target name, prefixed with its scope name.
  - Database name, where the driver needs one (empty by default).
  - Read-only: off by default. What the session may do is set by the brokered user's database permissions, which
    Boundary controls (read-only in nearly every case); the IDE flag is an extra guard the developer may tick
    (owner's decision, 2026-12-17). The plugin has no rule based on target or scope names.
  - Global or project-level storage, as the developer chooses.
- The dialog creates a regular Database Tools data source whose authentication is "Boundary" (5.5), with the
  controller, the target id, the scope id, the scope name and the target name stored as auth parameters. Its URL
  uses a placeholder host made from the target's name, such as `orders-demo-ro.boundary.invalid` (readable in the
  IDE, and the reserved `.invalid` domain never resolves) and the target's default port, so the data
  source cannot reach anything if the provider is ever skipped. It holds no credential.
- The browser marks targets that already have a data source, by controller and target id.
- "Use Boundary for an existing data source" switches a data source the developer already has (with its consoles
  and settings) to the "Boundary" authentication and the chosen target. A URL that carries credentials is refused
  with a repair; otherwise the URL is kept and rewritten per connection (5.5). The old user name is cleared and the
  old password is removed from the IDE's credential store.

### 5.5 Authentication provider "Boundary"

Registered on `com.intellij.database.connectionInterceptor` as a `DatabaseAuthProvider` with id `boundary`. It
overrides `getApplicability`: applicable to SQL Server data sources, and to every data source whose
authentication is already Boundary, so that a later driver change reaches the provider and gets its refusal
instead of a direct connection.

Auth parameters (through `getAuthParams`; whether they render well in the data source dialog is checked in the
Task 10 manual check): controller address, target id (required), the target's scope id, scope name and target
name, host id (optional), and an optional fixed local port.

A target is called by its id. When Boundary answers `NotFound` for the id, the plugin looks the target up once on
the same controller, by the stored scope id and target name, among targets it may authorize. When no scope id is
stored, the scope name must first resolve to exactly one scope on that controller. If exactly one target matches,
the plugin uses it; otherwise it reports the `NotFound` refusal. It saves the new id on the EDT only if the same
Boundary data source still belongs to the project and still names the old target.

Sessions, leases and the connection budget:

- A **lease** is one connection attempt's claim on a session. A data source's JDBC connections share a session
  when they ask for the same thing (controller, client, target, host and fixed port; a changed setting means a new
  session) and while it has **connection budget** left: the authorization's `connection_limit` minus the connection attempts
  made through the session's proxy, failed ones included (`-1` means no limit). The plugin counts them itself; it
  makes no other connections to a proxy. A connection that would exceed the budget gets a new session.
  A session whose expiration is less than a minute away, or whose proxy process ended, takes no new leases.
- A pending lease expires after three minutes because cancellation during JDBC login can skip both callbacks.
  If the login succeeds late, the plugin restores the original lease only while another lease has kept that
  exact session open. This spends no additional connection budget. If the session ended, the plugin closes
  the late connection. Attachment and expiry are mutually exclusive registry operations.
- A lease is made in `interceptConnection`, moved to the connection that `handleConnected` reports, and stays
  **provisional** until the listener reports that connection added. Database Tools sends no event for a connection
  whose preparation failed (section 3), and a connection that is still preparing is also not yet among the active
  connections, so absence proves nothing. A provisional lease is released only on positive evidence that its own
  connection is closed: `DatabaseConnectionCore.getRemoteConnection().isClosed()` returns true, or the call fails
  because the driver process is gone. The plugin checks each provisional lease 10 s after `handleConnected` and
  then every 10 s until it is confirmed or closed; an inconclusive check is retried. A sweep every minute applies
  the same check to confirmed leases as a safety net. A confirmed lease is released when the listener reports that
  exact connection closed. A session ends when it has no leases and no attempt in
  flight: `boundary sessions cancel -id <id>` against its own controller, then the proxy process tree stops.
- The plugin owns a session's cleanup from the moment it knows the session id, including when the credentials are
  missing, the response is malformed after the id, the proxy does not start, the connection or its preparation
  fails, the attempt is cancelled, or the IDE shuts down during an attempt. Cleanup runs in the plugin's own
  scope, not the attempt's, so a cancelled attempt still ends its session. Cancellation has a time limit and runs
  at most once; the proxy process tree stops even when cancellation fails; a failed cancellation is reported to the
  developer with the session id. During shutdown and plugin unload, new attempts are refused and all sessions end
  in parallel within 15 s.
- With a fixed local port, a data source has at most one live session: a new session is refused (fixed port in
  use) while an older one still holds the port.

On connect (`interceptConnection`):

1. Find a session of this data source with budget left, or open one: `boundary targets authorize-session -id
   <target> [-host-id <host>] -format json`, keeping `session_id`, `authorization_token`, `expiration`,
   `connection_limit`, `username` and `password` in memory only.
2. Start the proxy: `boundary connect -listen-addr 127.0.0.1 -listen-port 0 -format json` (or the data source's
   fixed port) with the token in `BOUNDARY_CONNECT_AUTHZ_TOKEN`. The proxy is ready when it prints its startup JSON
   line; the plugin checks that the line's `session_id` matches, its address is exactly `127.0.0.1`, and its port
   is valid (and equals the fixed port when there is one), takes the port from it, and keeps reading the process's
   output. No TCP probe is made. A fixed port that is in use is a refusal that
   names the port and the repair (choose another port or leave it empty).
3. Hand the connection to the driver profile (5.6), which sets the URL **and** the connection properties: the
   proxy's host and port, the brokered `user` and `password`, and the profile's required settings. The profile
   refuses a connection it cannot route through the proxy safely.
4. Return true.

On failure (`handleConnectionFailure`): when the failure is a login failure or the proxy has ended, and it is the
first failure of this attempt (`attempt == 0`), the plugin discards the attempt's lease, takes a lease on a new
session, rewrites the same `ProtoConnection` through the profile again, and returns true. Database Tools then retries
with that `ProtoConnection` without calling `interceptConnection` again. Otherwise it removes the password from the
`ProtoConnection`, releases the lease, and **throws** a `java.sql.SQLException` with the failure's text, SQL
state `08001` and no cause (for a second login failure: retry exhausted; for any other driver failure: the
connection failed, with the driver's SQL state when it is a valid five-character state). Throwing, not returning
false, ends the attempt with the plugin's message and keeps the IDE's own credential handling out of it (section
3); an `SQLException` reaches the caller unwrapped, while Database Tools wraps other checked exceptions.
`handleNullConnection` releases the lease and throws the same way.

A session lives only as long as the data source is connected (owner's direction on 2026-12-17: follow best
practice; settled as the shortest lifetime). When the IDE disconnects a data source, by the developer or by its
inactivity timeout, the next connect opens a new session with new brokered credentials, at the cost of about one
second.

Failures are typed, and each has its cause and its repair text in one place: signed out, permission denied, target
not found, no worker available (`FailedPrecondition`), another API refusal (named by its kind only when the kind is
a known one), controller unreachable, unreadable response, client missing, client too old, no controller
configured, controller differs from the default, unsupported environment, unsupported driver, unsupported SQL
Server setting, fixed port in use, proxy did not start in time, retry exhausted, connection failed, session
cancellation failed. Messages never
quote the CLI's output: neither a success response nor an error's free text.

### 5.6 Driver profiles

A table that maps a Database Tools driver to its proxy rules. Adding a database is adding a row. A profile owns
both the URL and the connection properties of a proxied connection: it removes or overrides every property that
could route around the proxy, and refuses the connection when it cannot. For SQL Server the profile reads the
Microsoft URL form `jdbc:sqlserver://[host[\instance][:port]][;key=value]*` (values may be wrapped in `{}`), and
compares keys without case in the URL and in the properties. A routing, credential or authentication key that
appears more than once (in the URL, or in the URL and the properties), any other key that appears more than once
with different values, an unreadable URL, or a setting the proxy cannot carry is a refusal, never a guess.

| Profile | Driver | Default port | Proxy rules | First release |
|---|---|---|---|---|
| SQL Server | Microsoft JDBC (`com.microsoft.sqlserver.jdbc.SQLServerDriver`) | 1433 | URL host and port to the proxy; remove the instance name; `trustServerCertificate=true`; keep `databaseName` and `encrypt`; remove `serverName`/`server`, `portNumber`/`port`, `instanceName`, `user`/`userName` and `password` from URL and properties, then set the brokered `user` and `password` as properties; refuse `failoverPartner`, `multiSubnetFailover=true`, `integratedSecurity=true`, `authentication`, `authenticationScheme` and `accessToken` | 1.0 |
| Amazon DocumentDB / MongoDB | MongoDB | 27017 | host and port to the proxy; `directConnection=true`; remove `replicaSet`; `tlsAllowInvalidHostnames=true` when TLS is on; keep the CA bundle | 1.1 |
| PostgreSQL | PostgreSQL | 5432 | host and port to the proxy; `sslmode` no stricter than `require` | later |
| Redis | Redis | 6379 | host and port to the proxy | later |

Every SQL Server driver that Database Tools offers has a profile (owner's decision, 2026-12-18, after the first
manual check showed that Rider's default is JetBrains' .NET driver and that the team's existing data sources use it):

| Profile | Driver | Connection string | Proxy rules |
|---|---|---|---|
| SQL Server (JetBrains .NET) | `com.jetbrains.jdbc.sqlserver.SqlServerDriver` (`sqlserver.jb`), which runs .NET `SqlClient` | an ADO.NET connection string in the URL field: `Server=host[\instance][,port];key=value;…` | `Server` (and its aliases `Data Source`, `Address`, `Addr`, `Network Address`) to `127.0.0.1,<port>`; remove the instance; `TrustServerCertificate=True`; keep `Database`/`Initial Catalog` and `Encrypt`; credentials only as the brokered user and password, never kept from the string; refuse `Integrated Security`/`Trusted_Connection` true, `Authentication`, `Failover Partner`, `MultiSubnetFailover` true and `AttachDbFilename`; `ConnectRetryCount=0` |
| SQL Server (jTDS) | `net.sourceforge.jtds.jdbc.Driver` (`sqlserver.jtds`) | `jdbc:jtds:sqlserver://host[:port][/database][;key=value…]` | host and port to the proxy; remove `instance`; keep `ssl` as it is, except `authenticate` (which checks the certificate's host name, which is the real server's) becomes `require`, which keeps the connection encrypted the same way `trustServerCertificate=true` does for Microsoft's driver; never `request` or `off` when the data source asked for more; refuse `domain` (Windows authentication) and `namedPipe=true` |

Both Microsoft JDBC and JetBrains .NET refuse `ApplicationIntent=ReadOnly` (including `Application Intent`) in
either channel. An availability-group listener can route that login to another server outside the proxy. The
IDE's read-only guard is separate. A server can still send routing information without a read-only request;
neither profile can enforce network isolation against an unsolicited server redirect.

jTDS 1.3.1 negotiates SSL only with TDS 8.0 (the SQL Server default). Any other explicit protocol version is
refused when `ssl` is not `off`. Because jTDS can log login packets before encryption, the provider also checks
the data source's JDBC logging option and the remote driver's process-level logging flag before authorization.
After disabling logging, restart the driver process to clear its configuration.

The connection-string grammar, key aliases and how each driver takes the user and password are confirmed by the
driver's documentation and a test against a real SQL Server before the profile ships.

### 5.7 Secrets

- The brokered password and the authorization token live only in the memory of the session object, and are cleared
  when the session ends. The authorization token reaches only the proxy process, through its environment. The
  password reaches the JDBC driver through the IDE's own channel (the connection properties, which the IDE passes
  to its driver process).
- The brokered user name is not a secret (A1).
- The data source's own password storage is left unused: the provider sets the password per connection.
- Logs and messages carry target ids, session ids, ports, process ids and failure categories; never passwords,
  tokens or the CLI's raw output. Parsing failures are converted into categories without keeping the parser's
  exception or its input. Types that hold raw output, a child environment, an authorization or a lease have a
  `toString()` that names no value; identifiers are checked against Boundary's id form before they are logged.
- When a session ends, the plugin drops every reference to its authorization; the ended session cannot return
  the password.
- Cancelling a session closes the network path to the database at once. Whether the brokered credentials are also
  revoked then depends on the controller's credential library and Vault lease settings, which Infrastructure owns;
  the plugin makes no claim about it.

### 5.8 Compatibility

- Support 2026.2 (build 262) and later when the Plugin Verifier shows the API used is the same in 2026.2, else 2026.3
  (build 263) and later (owner's decision, 2026-12-17). The decision is made when the provider exists (Task 10 of
  the plan), not on the empty scaffold, and checked again when the UI exists (Task 12). When 263 is needed, the
  build platform, the verifier's IDE list, the metadata and the acceptance machines change together.
- The extension point is Experimental: CI runs the Plugin Verifier against the latest EAP so a break shows before a
  release.

### 5.9 Tests

- Unit tests: response parsing from separate stdout and stderr, the failure categories, client discovery per
  operating system (with a fake file system), every driver profile's URL and property rules, lease and budget
  rules, cleanup on every failure path.
- Integration tests with a fake `boundary` program that each test scripts per command (responses, exit codes,
  streams, delays, startup lines, session ids, a proxy that forwards to a local listener), and that checks the
  environment it receives and records only booleans.
- IDE tests: platform tests that drive the real Database Tools connection path, as the spike did, against the fake
  client and a local listener; an opt-in variant runs against a real controller and a read-only SQL Server target.
- CI: build and tests on Windows, macOS and Linux runners, on every pull request and every push to `main` (owner's
  decision, 2026-12-17, over a cheaper Linux-only pull request run). The Plugin Verifier runs on Linux only, one job
  per IDE family (IntelliJ IDEA Ultimate, Rider, DataGrip, GoLand): its result does not depend on the operating
  system, and verifying all twelve IDE builds in one job ran out of disk (owner's decision, 2026-12-18). Rider is
  verified on its listed releases only, because its installer cannot be verified and the automatic release
  selection only produces installers; the EAP is verified through the other three IDEs.
- Manual acceptance per release on the owner's three machines (decided 2026-12-17), each with a different Boundary
  client so the three kinds of user are covered:

  | Machine | IDEs | Boundary client | Controller address from |
  |---|---|---|---|
  | Windows 11 | Rider 2026.3, DataGrip | CLI 0.21.3 (winget) and Desktop 2.7.1 (bundled CLI 1.2.0+ent) | `BOUNDARY_ADDR` |
  | macOS 27.3, arm64 | Rider 2026.2 and 2026.3 | Desktop 2.7.1 only, in `~/Applications` | Desktop's `config.json` |
  | Ubuntu 22.04 in WSL (WSLg) | Rider 2026.2 | CLI 0.21.3 only, in `~/.local/bin`, keyring type set to Secret Service | plugin settings |

  GoLand uses the same Database Tools and is not tested separately. SQL Server targets in 1.0; DocumentDB in 1.1.

## 6. Spike results

The spike (branch `spike/interceptor`, deleted after Checkpoint A) was a throwaway provider and listener, driven
headless by a platform test through `DatabaseConnectionManager` against a real read-only SQL Server target, on Windows with
IntelliJ IDEA 2026.2.5 as the test IDE, on 2026-12-17.

- Q1. Yes. `setUrl` to `127.0.0.1:<proxy port>` plus `user`/`password` in the connection properties connected
  SQL Server through the proxy; `select 1` returned 1 on two consoles. The data source's own authentication did not
  interfere.
- Q2. Deferred to 1.1 with DocumentDB; no DocumentDB target exists yet.
- Q3. Windows: Desktop's sign-in is not visible to the CLI (section 3). macOS: open; Desktop has not been started on
  the Mac yet. Checked in acceptance, with Desktop's `config.json` folder on macOS and Linux.
- Q4. `interceptConnection` runs once per JDBC connection (two consoles, two calls, one shared session).
  `connectionChanged(added = false)` marks each closed connection; the spike ended the session when none of the data
  source's connections remained.
- Q5. The `getAuthParams` text parameter is stored in the data source's additional properties and read back at
  connect. How it renders in the data source dialog is not measured headless; the Task 10 manual check covers it.
- Q6. CLI 0.19.5, 0.20.3 and 0.21.3 all work for the calls used; the minimum is 0.19.5 (5.2).
- B2. After `handleConnectionFailure` returned true, the retry used the same `ProtoConnection` and
  `interceptConnection` was not called again; correcting the password on that `ProtoConnection` made the retry
  connect. The first failure has `attempt == 0`.
- B3. `connect -listen-port 0 -format json` printed its startup line in the IDE run, with the session id of the
  authorization; no TCP probe was needed.
- B5. SQL Server's login failure carried the brokered user name, and `connectionFailed` received it before
  `handleConnectionFailure` ran. The password and the token did not appear in the spike's log or in the failure.
- Second spike (same harness, 2026-12-17), four scenarios: two login failures with the default and with
  `setAskPassword(false)`, a throw on the second failure, and a failing initialization script. Results are in
  section 3 (terminal failures, failed preparation). All four sessions ended (`terminated`).
- Test harness notes: the 2026.2.5 test IDE logs an error for an action group that no loaded module defines
  (`Internal.Java`), which fails a platform test unless ignored; `createBlocking()` needs a cancellable context,
  `createBlockingNonCancellable()` does not. On Windows, the test framework could not delete the test project folder
  after a connection; the JDBC driver process probably still held it.

## 7. Left to the builder

- Package and class layout, coroutine and threading details, the settings UI, icons and wording.
- How a process tree is stopped on each operating system.
- Creating the Marketplace vendor organization, the signing certificate and the CI publish token, when the release
  is prepared (owner).

## 8. Open items

- Q3 on macOS (Desktop sign-in visibility), and Desktop's `config.json` folder on macOS and Linux: acceptance.
- The client's exact message when Linux has no usable credential store: taken from Boundary's source
  (`internal/cmd/base/keyring.go`) and checked in acceptance; not measured, because a failed store can print the
  developer's token.
- Whether the GUI shows a credential prompt when the provider throws on the second failure: Task 10 manual check.
- OIDC sign-in with CLI 0.19.5 and 0.20.3 is untested; if it fails in acceptance, the minimum rises.
- A Boundary target for DocumentDB to test against.
- Production targets: their connection limit, maximum session length and any extra controls. The session rules (5.5)
  adapt to the limit; anything beyond that comes back to this document.

## 9. Calls made without the owner (to confirm while reading)

Settled by Claude on 2026-12-17:

- Remote Development and remote dev hosts are out of the first release, detected and refused (N5).
- Password/LDAP sign-in and Linux without an OS credential store are out of the first release, reported (N6).
- The plugin shares the CLI's default token instead of keeping its own token name (5.3).
- Each plugin-made data source stores its controller address (5.3).
- Targets are called by id, with a one-time lookup by scope name and target name after `NotFound` (5.5).
- Session sharing follows the authorization's connection budget instead of assuming no limit (5.5).
- An action switches an existing data source to Boundary, so consoles and settings survive (5.4).
- jTDS is supported without weakening TLS (`authenticate` becomes `require`, never lower), and JetBrains' .NET driver
  is supported (owner's decision, 2026-12-18; N7 withdrawn).
- The minimum client version is the lowest tested one, 0.19.5 (5.2).
- Only targets whose `authorized_actions` allow `authorize-session` are offered (5.4).
- In 1.0 a data source's controller must equal the developer's default controller, because the CLI's single
  sign-in would otherwise go to another server (5.3).
- A terminal failure throws instead of returning false (5.5), so the IDE's credential prompt stays out of it.

## 10. Plan review at Checkpoint A

An independent review of the plan (OpenCode Company, `openai/gpt-6.3-astra`, variant high, 2026-12-17) found six
blockers and seventeen major findings; its verdict was "revise before implementation". All were accepted. Where
this document changed:

| Finding | Change |
|---|---|
| B1 applicability, `interceptConnection` return | 3, 5.5 |
| B2 retry reuses the `ProtoConnection` | 3, 5.5; measured in 6 |
| B3 readiness probe uses connections | 3, 5.5; measured in 6 |
| B4 driver properties override the URL | 3, 5.6 |
| B5 user name in login failures | A1 (owner's decision), 5.7; measured in 6 |
| B6 first hidden upload is manual | 3, 5.1 |
| M1 leases per attempt, M2 connection budget, M3 cleanup ownership | 5.5 |
| M7 sign-in output and storage, M8 inherited environment, M11 environment check before every launch | 5.3 |
| M9 no raw CLI text in messages, M17 typed failures with repairs | 5.5, 5.7 |
| M12 converting a data source with credentials in its URL, M16 target eligibility | 5.4 |
| M13 jTDS TLS downgrade | N7, 5.6 |
| M14 compatibility decided on the empty scaffold | 5.8 |
| M4, M5, M6, M10, M15 and the minor findings | the plan |

A second round (same reviewer, 2026-12-17, commit `3ca2f56`) found three new blockers; the first two were measured
in a second spike (section 6):

| Finding | Change |
|---|---|
| Returning false does not end the attempt cleanly | measured in 3; 5.5 throws on terminal failures |
| Failed preparation sends no disconnect event | measured in 3; 5.5 provisional leases, check and sweep |
| Sign-in verification loses the evidence | 5.3 two facts per result, `scopes list` check |
| Session identity, fixed-port replacement | 5.5 |
| Secret-bearing representations, bounded cleanup, environment policy | 5.3, 5.5, 5.7 |
| Routing grammar, authentication settings, placeholder host, applicability | 5.4, 5.5, 5.6 |
| Target and controller identity | 5.3, 5.5 |
| Compatibility and release ordering, interface and harness corrections | 5.8 and the plan |

A third round (same reviewer, 2026-12-18, commit `a1bf571`, a check of the changes only) found the revision mostly
sound and four things to fix before implementation; all were accepted:

| Finding | Change |
|---|---|
| A connection still preparing looks the same as one whose preparation failed | 5.5 releases a provisional lease only on positive evidence of closure |
| Database Tools wraps checked exceptions other than `SQLException` | 5.5 throws `SQLException` at the IDE boundary; a "connection failed" category |
| Production driver matching was widened for a test driver | the plan: Microsoft driver only in production, a test-only profile in the IDE test |
| Contradictions between plan steps and interfaces | the plan |
