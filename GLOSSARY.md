# Boundary for JetBrains Database Tools

Connecting JetBrains IDE data sources to databases that are reachable only through HashiCorp Boundary, with
credentials that Boundary brokers per session.

## Boundary

**Controller**:
The Boundary server a developer signs in to and asks for sessions, identified by its address.
_Avoid_: Boundary server, cluster, Boundary URL

**Scope**:
A Boundary container that holds targets: an organization, or a project inside an organization.
_Avoid_: Environment, folder

**Target**:
A database endpoint that Boundary lets a developer reach; the plugin works with targets of type `tcp` only.
_Avoid_: Host, server, connection

**Session**:
One authorized use of a target by one developer, with an expiration, that carries its own brokered credentials.
_Avoid_: Connection, login

**Brokered credentials**:
The database user name and password that Boundary hands out for one session. The password is secret; the user name
is not (database login failures name it).
_Avoid_: Database password, static user, secret

**Lease**:
One connection attempt's claim on a session; provisional until the IDE reports the connection open, then confirmed.
The session ends when it has no leases left.
_Avoid_: Reference count, handle

**Connection budget**:
How many more connections a session's proxy will accept: the session's connection limit minus the connections
already made through it.
_Avoid_: Free connections, pool size

**Proxy**:
The local listener on the loopback address that carries a session's traffic to the target.
_Avoid_: Tunnel, port forward

**Auth method**:
A way to sign in to a controller; each scope can have a primary one, and several can share a display name. The plugin
uses the organization scope's primary OIDC method unless the developer chooses another.
_Avoid_: Login provider, SSO (two methods can have the same name)

**Sign-in**:
The developer's authentication to a controller, held by the Boundary client, separate from any session.
_Avoid_: Login token, Boundary token (in user-facing text)

**Boundary client**:
The `boundary` executable the plugin drives: the stand-alone Boundary CLI, or the CLI bundled with Boundary Desktop.
_Avoid_: Boundary CLI (when Desktop's bundled CLI is meant too), agent

## IDE

**Data source**:
A database connection definition in the IDE's Database Tools.
_Avoid_: Connection, database

**Boundary data source**:
A data source whose authentication is Boundary: it names a target and never holds a credential.
_Avoid_: Boundary connection

**Target browser**:
The IDE view that lists the targets a developer may reach and creates Boundary data sources from them: the Boundary
tool window and the "Boundary Target…" entry of the Database view show the same browser.
_Avoid_: Target list, Boundary panel, target picker

**Driver profile**:
The rules that make one database driver work through a proxy; one per driver, so a database can have several (SQL
Server has three).
_Avoid_: Database adapter, driver config
