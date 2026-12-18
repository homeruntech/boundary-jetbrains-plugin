# Drive the Boundary client instead of implementing Boundary's protocols

The plugin runs the `boundary` executable (the stand-alone CLI, or the CLI bundled with Boundary Desktop) for
sign-in, target listing, session authorization, the proxy and session cancellation. It does not call the controller
API itself and does not implement the worker proxy protocol in the JVM.

The alternative was a plugin with no external dependency, but it means reimplementing a security-sensitive protocol
(a WebSocket to the worker, secured with the session's certificate) that HashiCorp may change between releases,
plus every authentication method. Boundary Desktop already ships the CLI, so every developer who uses Boundary at all
already has a Boundary client, and the plugin inherits the client's token storage, auth methods and protocol updates.

Accepted 2026-12-17 by Deniz İrgin.

## Consequences

- The plugin needs a Boundary client on the machine and finds it (design section 5.2); a missing client is a
  reported, repairable state.
- The plugin depends on the client's JSON output and exit codes, so a minimum client version is enforced and tests
  pin the JSON shapes.
- The plugin never holds the developer's Boundary auth token; the client keeps it in the OS credential store.
- The client reads settings from its environment (for example an inherited `BOUNDARY_TOKEN` wins over the
  credential store, and `BOUNDARY_CONNECT_EXEC` starts another program), so the plugin builds each child process's
  environment itself instead of passing on the IDE's (design section 5.3; added at Checkpoint A, 2026-12-17).
