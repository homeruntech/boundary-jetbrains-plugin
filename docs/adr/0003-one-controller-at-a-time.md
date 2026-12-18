# One controller at a time

A Boundary data source may only use the developer's default controller: the address from the plugin settings, else
`BOUNDARY_ADDR`, else Boundary Desktop's `config.json`. When a data source names another controller, the plugin
refuses the connection with a repair before it starts any Boundary client process.

The Boundary client keeps one sign-in, under one token name, whatever the controller, and sends it to whichever
controller a call names. A data source's settings can come from a project file that someone else wrote. Without this
rule, a project could point a data source at a server it controls and receive the developer's Boundary token on the
first connect. The alternative, one sign-in per controller with separate token names, needs the plugin to manage token
names and sign-ins per controller, which no current user needs.

Settled during the plan revision of 2026-12-18 (design sections 5.3 and 9); the owner approved the revised plan.

## Consequences

- Every Boundary data source still stores its controller address, so supporting several controllers later needs no
  migration of data sources, only per-controller sign-in.
- A developer who changes the default controller sees a refusal on data sources made for the old one, with a repair
  that names both places to change.
- The check runs before client discovery and before any process launch; it compares addresses after normalizing a
  trailing slash.
