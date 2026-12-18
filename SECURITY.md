# Security policy

Report security issues against the latest stable version. Include the affected version if you found the
issue in an older build. Security fixes are targeted at the current release line.

## Report privately

Use [Report a vulnerability](https://github.com/homeruntech/boundary-jetbrains-plugin/security/advisories/new)
on GitHub. If the form is unavailable, contact the vendor through the
[JetBrains Marketplace listing](https://plugins.jetbrains.com/plugin/37486-boundary-for-database-tools)
and request a private channel. Do not post vulnerability details in public issues or pull requests.

Include your OS, IDE build, plugin and Boundary client versions, driver, expected behavior and a minimal
reproduction with synthetic values. For example, describe whether a password reached a log or a connection
bypassed its proxy. Do not send raw CLI responses, tokens, passwords, private keys, full IDE logs, internal
host names, target IDs or screenshots of real databases.

If a credential may have been exposed, end the affected session and contact your administrator to revoke
the credential. Closing the local proxy alone does not establish that the credential has been revoked.
