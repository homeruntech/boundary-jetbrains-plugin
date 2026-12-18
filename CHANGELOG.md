<!-- Adapted from the IntelliJ Platform Plugin Template; see NOTICE. -->
<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Boundary for Database Tools Changelog

## [Unreleased]

## [1.0.0] - 2026-12-18

### Added

- Sign in to Boundary with your browser from the tool window or settings.
- Sign in from a notification when a connection fails because you are signed out of Boundary.
- Browse the Boundary targets you can access and create a SQL Server data source for a target.
- Create, convert, and connect SQL Server data sources with JetBrains .NET and jTDS as well as Microsoft JDBC.
- Convert existing Microsoft SQL Server data sources while keeping their URLs and consoles and clearing saved credentials.
- Connect through a local Boundary proxy with brokered credentials and end the Boundary session when you disconnect or close the IDE.
- Use either the standalone Boundary CLI or the CLI bundled with Boundary Desktop.
- Choose the database from the databases you can access, and see the schema tree right after creating a data source.
- Refuse settings that would bypass the Boundary proxy or weaken encryption, such as read-only routing
  (`ApplicationIntent=ReadOnly`) and jTDS protocol versions that cannot negotiate TLS.
- Refuse jTDS connections while JDBC logging is on, because jTDS can log login packets.
