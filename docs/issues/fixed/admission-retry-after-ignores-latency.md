# The admission 503's `Retry-After` ignores the measured connect latency

Found on 2026-12-20, while [updating `backpressure.md`](../../drafts/backpressure-stale-export-status.md). Present since
`691843a` (2026-10-16), which switched `Main` to `OpenTelemetryMeterRegistry`. Fixed.

## The problem
When more than `maxInFlightConnects` connects are in flight, the gateway answers **503**. Its `Retry-After` should be
the 0.9 quantile of `wsgw.connect.latency`, jittered ([backpressure.md](../../backpressure.md) §2.4.1). In a running
gateway it is always `defaultAdmissionHoldDown` instead, jittered: 5-10 seconds with the default of 10.

`defaultAdmissionHoldDown` is meant only for the time before the first connect has completed.

## Impact
- **App faster than the default:** refused clients wait longer than they need to. If connects take well under a
  second, they should be told 1 second, not 5-10.
- **App slower than the default:** clients come back too early and are likely to be refused again. This needs a
  `connectWaitTimeout` above `defaultAdmissionHoldDown`; both are 10 seconds by default.
- The 503 itself, the jitter and the circuit breaker's own `Retry-After` are not affected.

## Cause
- `ConnectionRequest.connectLatencyTailSeconds()` reads the quantile back from the exported timer, with
  `takeSnapshot().percentileValues()`.
- `OpenTelemetryMeterRegistry`, as `Main` builds it, drops `publishPercentiles`, so that array is always empty. The
  method then returns 0, which the caller takes to mean "no samples yet".
- For the same reason, no `quantile` series is exported for this meter.

Checked by recording 100 samples of 4 seconds in each registry, on the gateway's own classpath:

| Registry | `percentileValues()` |
|---|---|
| `SimpleMeterRegistry` (tests) | 3.89 s at 0.9 |
| `OpenTelemetryMeterRegistry` (`Main`) | empty |

## Why the tests pass
`ConnectIT.excessInflightConnectThrows503` covers this `Retry-After`, but `WsgwTestContext` passes `Wsgw` a
`SimpleMeterRegistry`, which does track the quantile.

## Options for the fix
1. **Keep the estimate apart from the exported meter (recommended).** `ConnectionRequest` records each latency twice:
   in the exported timer, and in a private one that it alone reads, for example in its own `SimpleMeterRegistry`. The
   `Retry-After` then no longer depends on which registry is used for export. `CircuitBreaker` already keeps its
   count apart from the exported meters in the same way.
2. **Turn percentiles on in `Main`**, with `setMicrometerHistogramGaugesEnabled(true)` on the registry's builder. One
   line, and it exports the quantile too. But the method is deprecated, it adds a gauge per bucket for
   `wsgw.push.duration` and `wsgw.push.inflight`, and the `Retry-After` would still depend on the export setup.

A probe confirmed that the quantile can be read back with either.

## Done when
- A test fails without the fix: the `Retry-After` check of `excessInflightConnectThrows503`, run with an
  `OpenTelemetryMeterRegistry`. That registry can't be read back, so the test's check of the in-flight gauge has to
  stay with the `SimpleMeterRegistry` version.
- `backpressure.md` no longer describes the bug: the note in §2.4.1, two entries in §5.3 (`maxInFlightConnects` and
  `wsgw.connect.latency`) and two rows in §5.6 (`defaultAdmissionHoldDown` and `wsgw.connect.latency`). With option 2,
  also the paragraph on Prometheus names before §1, which says that no `quantile` series is exported.
