# Support every SQL Server driver Database Tools offers

Boundary data sources work with all three SQL Server drivers of Database Tools: Microsoft's JDBC driver, JetBrains'
.NET driver (Rider's default) and jTDS. Each has its own driver profile. This reverses the earlier decision (design
N7, 2026-12-17) to support Microsoft's driver only.

The first manual check in Rider showed that Rider creates SQL Server data sources with JetBrains' .NET driver, that
the team's existing data sources use it, and that the provider does not appear for it. A plugin that only works after
switching drivers fails the people it was built for. jTDS had been left out because an earlier rewrite lowered its TLS
setting; the rule below keeps its encryption instead.

Rules that come with the decision:

- Brokered credentials go to every driver as JDBC properties, never inside the URL or connection string, because
  Database Tools logs the rewritten URL. Both added drivers were checked to accept them that way. JetBrains' .NET
  driver appends the properties to its connection string inside its own process, so the profile quotes the values.
- TLS is never weakened below what the data source asked for. The proxy's certificate names the real server, so
  certificate checks that compare the host name are relaxed the same way for all three drivers
  (`trustServerCertificate=true`, `TrustServerCertificate=True`, and jTDS `ssl=authenticate` becomes `require`);
  encryption itself stays on.

Accepted 2026-12-18 by Deniz İrgin.

## Consequences

- Three SQL Server profiles to maintain, each with its own grammar and refusal rules; a new database is still one
  more profile, not new machinery.
- Acceptance must connect with each driver against a real server and check the .NET driver's own logs for
  credentials, which the plugin cannot inspect from the JVM.
