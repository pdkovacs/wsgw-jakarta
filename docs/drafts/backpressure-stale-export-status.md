# backpressure.md: metrics are exported now

Draft, 2026-12-19. `docs/backpressure.md` §5 still says that the gateway's metrics stay in a
`SimpleMeterRegistry` and are not scrapeable, but `Main` now passes `Wsgw` an
`OpenTelemetryMeterRegistry`. Update those passages, and the `[partial]` statuses in §5.6 that
have no other gap.
