# Follow the measured Database Tools connection contract, not the interface's look

The provider follows how Database Tools behaves, as measured in two spikes against a real target (design sections 3
and 6) and read from the IDE's bytecode in three reviews, even where the interface suggests something simpler:

- A terminal failure **throws** a `java.sql.SQLException` with the plugin's message and no cause, instead of returning
  false. Returning false hands the failure to the IDE's own credential handling, which can prompt for a password and
  call the provider again; Database Tools passes an `SQLException` through unwrapped and wraps other checked
  exceptions.
- A retry after the first failure rewrites the **same** `ProtoConnection` with a new session, because Database Tools
  retries with that object without calling `interceptConnection` again. The first failure has `attempt == 0`.
- A lease stays **provisional** after `handleConnected` until the listener reports the connection added, and is
  released only on positive evidence that its own connection closed (`isClosed()`, or the driver process gone).
  When preparation fails after `handleConnected`, Database Tools sends no listener event at all, and a connection
  that is still preparing is also absent from the active connections, so absence proves nothing.
- A pending lease has its own deadline. When the developer cancels a connect while the driver is logging in, the
  provider gets neither `handleConnected` nor a failure callback.

The alternative was the straightforward reading of the interface: return false to give up, release on disconnect
events, trust the attempt's coroutine to signal cancellation. Each of these leaked a session or a password, or showed
a credential prompt, in a measured case.

Settled by measurement on 2026-12-17 and 2026-12-18 (Claude, with reviews by GPT-6.3 Astra and Claude Fable 5.2).

## Consequences

- Code that looks redundant here is load-bearing; the IDE tests named after these cases (two login failures, failed
  preparation, slow preparation, cancelled connect) guard it.
- The Database Tools interceptor API is marked Experimental. A new IDE version can change this behavior; the Plugin
  Verifier catches signature changes, but behavior changes need the IDE tests and the manual check to run again.
