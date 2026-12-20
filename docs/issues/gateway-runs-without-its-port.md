# The gateway keeps running when it can't open its port

Found on 2026-12-20, while testing the shutdown with a port that was already taken. Open; the fix is clear.

## The problem
If its port is taken, the gateway logs an error from Tomcat, but then carries on as if it had started:

```
INFO  Listening   port=-1
```

The process keeps running, but accepts no connections. The same goes for any other reason the port can't be opened,
such as a port below 1024 without the permission for it.

## Cause
By default, embedded Tomcat only logs the error when a connector fails. `tomcat.start()` returns normally, so `Main`
never gets to its `catch` block, which would log "Top-level application error" and exit with status 1.

Tried with Tomcat 11.0.22 on its own, on a taken port:

| `throwOnFailure` of the connector | What `tomcat.start()` does |
|---|---|
| not set (as now) | returns; connector `FAILED`, server `STARTED`, port -1 |
| `true` | throws a `LifecycleException`, caused by `BindException: Address already in use` |

## Impact
- Whoever started the gateway believes it is running: the process is alive, and its last line says "Listening". Nothing
  restarts it.
- Likely when it is started directly on a machine, next to another program. Unlikely in Kubernetes, where each pod has
  its own ports. If it did happen there, our deployment wouldn't notice, as it has no readiness probe.
- The e2e app and the driver have the same problem: `EmbeddedTomcat.create` doesn't set it either.

## Fix
- `tomcat.getConnector().setThrowOnFailure(true)` in `Wsgw.start()` and in `EmbeddedTomcat.create()`. `Main` already does
  the rest.
- A test that starts the gateway on a taken port and expects an exception.
