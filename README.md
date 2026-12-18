# Boundary for Database Tools

Connect to SQL Server through [HashiCorp Boundary](https://developer.hashicorp.com/boundary) from Rider,
DataGrip, GoLand or IntelliJ IDEA Ultimate. Pick a target and a database, then open a query console as usual.
The plugin starts a local proxy and passes the credentials Boundary provides to the driver. You don't need
to open Boundary Desktop, copy a password or maintain a fixed local port.

## Install

Use the [JetBrains Marketplace listing](https://plugins.jetbrains.com/plugin/37486-boundary-for-database-tools)
once JetBrains approves the release. The listing is hidden from search, so use the direct link.

For a manual installation, download the `-signed.zip` asset from a
[release](https://github.com/homeruntech/boundary-jetbrains-plugin/releases) that includes one.
In **Settings → Plugins → ⚙ → Install Plugin from Disk…**, select the ZIP without extracting it.
The GitHub source archives are not installable plugins.

The [v1.0.0 tag](https://github.com/homeruntech/boundary-jetbrains-plugin/tree/v1.0.0) preserves the
source tree used for the first Marketplace upload. The original signed ZIP has SHA-256
`1394f62df2d674d04ad18f2ee13279310b7c31e484b4d8b8a0fd01850b33d626`.

## Requirements

- [Boundary CLI](https://developer.hashicorp.com/boundary/install) 0.19.5 or later, or Boundary Desktop with its bundled CLI.
- IntelliJ IDEA Ultimate, Rider, DataGrip, or GoLand 2026.2 or later, with Database Tools enabled.
- A reachable Boundary controller, OIDC sign-in and permission to authorize a TCP target that brokers
  SQL Server credentials. Connect to your organization's VPN if required.

## First connection

1. Open **Settings → Tools → Boundary**. Verify the detected client and controller. The plugin looks for
   the controller in Settings, then `BOUNDARY_ADDR`, then Boundary Desktop's configuration.
2. Select **Sign in** and complete OIDC sign-in in your browser. The plugin uses the CLI's sign-in.
   If you're already signed in to Desktop, you may still need this step.
3. With a project open, select **Database → + → Boundary Target…** or open the **Boundary** tool window.
   Choose a target, select **Create data source**, pick a database and click **Create**.
4. Open a query console for the new data source and try `SELECT 1`. If the database list is empty,
   check access and download any missing driver files in **Data Sources and Drivers → Drivers**.

You can also create a global data source from the Welcome screen. Enter the database name manually there;
loading the list and synchronizing schemas require an open project.

## How sessions work

- A new data source has a placeholder host such as `orders-demo-ro.boundary.invalid`. At connection time
  the plugin routes the driver to the proxy on `127.0.0.1`. Leave the local port blank for automatic selection.
- Connections to the same data source can share a session while it has connection budget left. The plugin
  does not save the brokered password in the data source. The CLI manages your sign-in in the OS credential store.
- When the last connection closes or the IDE exits normally, the plugin requests session cancellation and
  stops its proxy. Credential revocation depends on your Boundary and credential provider configuration.
- A new connection can get a fresh session after expiry. The plugin does not replay interrupted queries.
  If your sign-in expires, use the **Sign in** notification and reconnect.
- The database user determines what you can access. The IDE's **Read-only** checkbox is an additional guard.

## Supported SQL Server drivers

- Microsoft JDBC
- JetBrains .NET (Rider's default)
- jTDS (SQL Server)

For targets on port 1433, the dialog selects the IDE's preferred SQL Server driver when supported, otherwise
Microsoft JDBC. You can choose any of the three. The proxy connects through loopback, so the Microsoft and
JetBrains drivers trust the server certificate. jTDS keeps its `ssl` setting except that `authenticate` becomes
`require`: encryption stays mandatory, but the driver no longer verifies the server certificate.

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

For safety the plugin also refuses `ApplicationIntent=ReadOnly` routing, which can redirect the driver
away from the proxy. With jTDS, turn off JDBC logging and restart the driver process. If you use SSL,
use TDS 8.0. See the [driver rules](docs/design.md#56-driver-profiles).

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

## Development

Use JDK 21. Run `./gradlew buildPlugin` to build the ZIP in `build/distributions/` and `./gradlew check` to
run the checks and tests. On Windows, use `.\gradlew.bat` instead of `./gradlew`.

To launch a sandbox using an installed IDE, set `LOCAL_IDE_PATH` to its installation folder and run
`./gradlew runLocalIde`.

The default tests run without a Boundary account or a live database. See [Contributing](CONTRIBUTING.md)
for the opt-in live test and [Releasing](RELEASING.md) for the signed artifact workflow.

[Design](docs/design.md) · [Architecture decisions](docs/adr/) · [Glossary](GLOSSARY.md) ·
[Changelog](CHANGELOG.md) · [Report a security issue](SECURITY.md)

## License

Copyright 2026 Homerun Technologies. Licensed under the [Apache License, Version 2.0](LICENSE).
See [NOTICE](NOTICE) for third-party attribution.
