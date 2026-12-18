# Boundary for Database Tools

Connect to SQL Server from JetBrains Database Tools through [HashiCorp Boundary](https://developer.hashicorp.com/boundary).
Browse the targets you can access, then connect through a local proxy using database credentials that Boundary
brokers for the session. You don't need to enter a database password, and the plugin doesn't save the brokered
password. Disconnecting or closing the IDE ends the session.

## Requirements

- [Boundary CLI](https://developer.hashicorp.com/boundary/install) 0.19.5 or later, or Boundary Desktop with its bundled CLI.
- IntelliJ IDEA Ultimate, Rider, DataGrip, or GoLand 2026.2 or later, with Database Tools enabled.
- A Boundary account with OIDC sign-in and access to a SQL Server target with brokered credentials.

## Supported SQL Server drivers

- Microsoft JDBC
- JetBrains .NET (Rider's default)
- jTDS (SQL Server)

For targets on port 1433, the dialog selects the IDE's preferred SQL Server driver when supported, otherwise
Microsoft JDBC. You can choose any of the three. The proxy connects through loopback, so the Microsoft and
JetBrains drivers trust the server certificate. jTDS keeps its `ssl` setting except that `authenticate` becomes
`require`: encryption stays mandatory, but the driver no longer verifies the server certificate.

## Install

Install from the hidden JetBrains Marketplace page: https://plugins.jetbrains.com/plugin/37486-boundary-for-database-tools
(available after JetBrains approves the upload).
After installing, you receive updates through the IDE.

## First use

1. Open the **Boundary** tool window or **Settings | Tools | Boundary**. Set the controller address if it is not
   detected, then select **Sign in** and complete sign-in in your browser.
2. In the **Boundary** tool window, select a target and click **Create data source**. Choose a SQL Server driver
   and optionally enter a database name.
3. Connect to the new data source from the **Database** tool window or open a query console for it.

## Convert an existing data source

Right-click a supported SQL Server data source in the **Database** tool window and select
**Use Boundary for an Existing Data Source**. Pick a target and click **Use selected target**, then reconnect.
Conversion keeps the data source, its URL, and its existing consoles. It clears the saved user name and
password and removes credential entries from the driver properties. Remove credentials embedded in the URL
and disable any SSH tunnel before converting.

## Not supported in 1.0

- JetBrains Remote Development (Gateway) and other remote IDE backends. Use a locally running IDE.
- Password or LDAP sign-in to Boundary. Use OIDC.
- Linux without a credential store supported by the Boundary client.
- Databases other than SQL Server.
- SSH tunnels on Boundary data sources. The Boundary proxy replaces the SSH tunnel.

## Troubleshooting

Find the message you saw below. The IDE fills in values shown as `{0}` and `{1}`.

### Client, controller, and sign-in

- No Boundary client was found. Install the Boundary CLI or Boundary Desktop, or choose the boundary executable in Settings | Tools | Boundary.
- The Boundary client is version {0}; the plugin needs {1} or later. Update it, or choose another boundary executable in Settings | Tools | Boundary.
- The Boundary client returned a response the plugin cannot read ({0}). Update the Boundary client, or report this with your client version.
- No Boundary controller address is set. Enter it in Settings | Tools | Boundary, or set BOUNDARY_ADDR before starting the IDE.
- The Boundary controller cannot be reached. Check your network or VPN and the controller address in Settings | Tools | Boundary.
- You are not signed in to Boundary. Sign in from the Boundary tool window, then connect again.
- Sign-in to Boundary did not complete. Try again; if your browser did not open, check the controller address in Settings | Tools | Boundary.
- The Boundary client cannot store your sign-in, because no credential store is available. Set up one the client supports (on Linux, a Secret Service such as GNOME Keyring, or pass), then sign in again.
- Only OIDC sign-in to Boundary is supported. Clear the auth method in Settings | Tools | Boundary, or enter an OIDC auth method.
- Several Boundary sign-in methods are available. Choose one in Settings | Tools | Boundary, then sign in again. If sign-in succeeds but target listing is denied, choose your organization's OIDC method, even if it has the same name as the global method.

### Data source and target

- Boundary connections are not supported in Remote Development yet. Use the IDE on your own machine for this data source.
- The {0} driver is not supported with Boundary. Change the data source's driver to Microsoft SQL Server.
- This data source uses an SSH tunnel, which Boundary replaces. Turn off SSH/SSL tunneling for this data source.
- This data source's URL contains a user name or password. Remove them from the URL, then switch the data source to Boundary.
- This data source sets {0}, which cannot work through a Boundary proxy. Remove it from the data source's URL and driver properties.
- This data source has no Boundary target. Enter the target id in the data source's Boundary settings, or create the data source from the Boundary tool window.
- This data source uses a different Boundary controller than the one in Settings | Tools | Boundary. Change one of them so they match; the plugin signs in to one controller at a time.
- Boundary does not know this target. Check the target in the data source, or pick it again in the Boundary tool window.
- Your Boundary user may not use this target. Ask for access to it, then connect again.

### Proxy, database, and session

- Boundary cannot serve this target right now (for example, no worker is available). Try again in a few minutes.
- Boundary refused the request ({0}). Ask your Boundary administrator, with the time of this message.
- Local port {0} is already in use. Choose another local port for this data source, or leave the port empty.
- The Boundary proxy did not start in time. Connect again; if it keeps failing, check the Boundary client in Settings | Tools | Boundary.
- The database refused the connection again with new Boundary credentials. Check that your Boundary user may use this database, then connect again.
- The connection through the Boundary proxy failed (SQL state {0}). Connect again; if it keeps failing, check the target with your Boundary administrator.
- The Boundary session {0} could not be cancelled. It ends by itself when it expires; you can also run: boundary sessions cancel -id {0}

## For developers

Use JDK 21. Run `./gradlew buildPlugin` to build the ZIP in `build/distributions/` and `./gradlew check` to
run the checks and tests. On Windows, use `.\gradlew.bat` instead of `./gradlew`.

To launch a sandbox using an installed IDE, set `LOCAL_IDE_PATH` to its installation folder and run
`./gradlew runLocalIde`.

The live SQL Server test is opt-in. Sign in to Boundary with the CLI, make your controller address available
as `BOUNDARY_ADDR`, and run `./gradlew test --tests '*LiveStageTest' -Dboundary.live.target=<target-id>` with the
ID of a SQL Server target that brokers credentials.
