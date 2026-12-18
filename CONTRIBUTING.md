# Contributing to Boundary for Database Tools

For a bug, include the IDE build, OS, Boundary client version, database driver and the smallest steps
that reproduce it. Use fictional examples. For security issues, follow [SECURITY.md](SECURITY.md).

## Build and test

Use JDK 21 and the checked-in Gradle wrapper. The first build downloads an IDE and needs several GB of
free space. Run these commands from the repository root:

```sh
./gradlew check buildPlugin
```

On Windows use `.\gradlew.bat check buildPlugin`. The installable ZIP is in `build/distributions/`.
The default suite uses a scripted Boundary client and local test drivers. It needs no sign-in, signing
key, Marketplace account or external database.

To try the plugin in an isolated IDE sandbox, set `LOCAL_IDE_PATH` to the installation directory of a
compatible IDE with Database Tools, then run `./gradlew runLocalIde`. Restart the sandbox after rebuilding.
The sandbox isolates IDE settings, but the Boundary CLI still uses your OS credential store.

The optional live test opens a real session. Use an authorized, read-only SQL Server test target.
Sign in with the CLI, set `BOUNDARY_ADDR` locally and pass the target ID as a system property:

```sh
./gradlew test --tests '*LiveStageTest' -Dboundary.live.target="$TEST_TARGET_ID"
```

## Where to make a change

Under `src/main/kotlin/com/homeruntech/boundary/`:

- `client/` discovers the executable, runs commands and parses responses.
- `session/` owns proxy lifetime, leases and the connection budget.
- `driver/` validates and rewrites URLs and driver properties.
- `ide/` adapts Database Tools callbacks, sign-in and schema synchronization.
- `ui/` contains the target browser and data source dialogs.

Read the [design](docs/design.md), [glossary](GLOSSARY.md) and relevant [decisions](docs/adr/) before
changing a connection path. Keep vendor-specific driver rules in the driver profile. A connection must
fail if the plugin cannot route it safely. The interceptor contract is experimental; compatibility checks
alone cannot detect a change to retry or cancellation behavior.

## Pull requests

1. Branch from `main`. For a bug, reproduce it with a failing test before fixing it.
2. Keep fixtures synthetic. Never commit real controller addresses, session output, logs, credentials or
   exported IDE settings. Avoid logging raw CLI output and driver exceptions.
3. Add user-visible changes to **Unreleased** in [CHANGELOG.md](CHANGELOG.md). Maintainers set the version.
4. Run the checks above. For connection changes, describe what you verified in the sandbox, including
   disconnect and failure handling. Mark anything you could not test.
5. Open a pull request against `main`. Use a conventional commit subject, for example `fix(driver): ...`.
   CI builds on Linux, Windows and macOS and verifies the four IDE families on Linux.

Contributions are made under the [Apache License, Version 2.0](LICENSE).
