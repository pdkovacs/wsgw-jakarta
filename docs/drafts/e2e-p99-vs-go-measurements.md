# E2E delivery P99: Java driver vs. the Go client's measurements

Draft, 2026-12-19. Findings from comparing the Java e2e driver's "P99 milliseconds" dashboard
field with the measurements in the Go repo (`pdkovacs/wsgw`, `test/e2e/doc/DONE.md` and its screenshots).

## 1. Is "P99 milliseconds" really in milliseconds?

Yes, if the Java driver is the source.

- Panel query (`e2e/grafana-dashboards/WSGW End-to-End Test Results Jakarta-1769334112550.json`):
  `histogram_quantile(0.99, sum by(le) (ws_e2e_test_delivery_duration_ms_bucket{runId="$runId"}))`.
- `Monitoring.java` records `duration.toNanos() / 1_000_000.0` into `ws.e2e.test.delivery.duration.ms`,
  with bucket boundaries 1 to 16000.
- The P99 is interpolated within buckets, so it is only as precise as the bucket edges
  (e.g. anything between 100 and 250 ms is estimated linearly in that bucket). It can even exceed the
  slowest delivery: compare it with `ws_e2e_test_delivery_duration_ms_max` (see section 4).
- The panel's red threshold is 80 (ms). It is a fixed dashboard setting, not a performance target: every
  Go run from 512 users up was red too. The panel has no `unit` configured, so Grafana shows a bare number.

Loose ends:

- Both meters use `.baseUnit("{call}")` (`Monitoring.java:31`), a leftover from the counters. It does not
  change the values.
- `Receiver.java` calls only `recordDeliveryDurationMs()`. Nothing feeds the `.us` meter, so the
  "P99 microseconds" panel has no data with the Java driver. (In the Go screenshots that panel reads a
  constant 10000, the top finite bucket edge: its histogram was saturated.)
- The `{call}` unit does not affect the exported name: `ws_e2e_test_delivery_duration_ms_bucket` is what
  Prometheus has.

## 2. What the Go repo measured

One message per user. Each of the `user-count` clients creates one message, addressed to a random
50-100% of all users (all of them for 10 or fewer users). Deliveries are therefore about 0.75 x N^2.

| Run | Deliveries | P99 (ms) | Source |
|---|---|---|---|
| `user-count=128` | ~12k | not available | `DONE.md`: whole run takes about 3 s; the referenced screenshot is missing |
| `user-count=256` | 47,896 | ~496 (`rate()`-based panel) | `image-1.png` |
| `user-count=512`, 16 app instances | 193,376 | 13,046 | `image-2.png` |
| `user-count=1024`, Postgres | 795,103 | 14,724 | `image.png` |
| `user-count=1024`, Valkey | 791,734 | 16,000 (top bucket edge) | `image-3.png` |

Notes:

- In `DONE.md` the 128-user run points at `image.png`, but that file is the 1024-user Postgres run
  (which `DONE.md` also uses later), so the 128-user screenshot is missing or was overwritten.
- `DONE.md` also lists `wsgw.push-message` (gateway-side span, from Tempo) percentiles at 1024 users:
  Postgres p50 48 / p95 375 / p99 614 ms, Valkey p50 59 / p95 401 / p99 638 ms. That is a different
  metric from the end-to-end delivery P99, which `DONE.md` says is much longer.
- `image-4.png` and `image-6.png` were not examined.

## 3. Comparable runs with the Java driver

Leave out `message-count`: it defaults to `user-count`, i.e. one message per user, as in the Go runs.
`user-count=100&message-count=1` sends a single message to 50-98 users, which is hundreds of times
lighter than any Go measurement and statistically meaningless at P99. (Run `e837929c`: 54 deliveries,
P99 shown as 248 ms, slowest delivery actually 164 ms.)

```bash
# ~12k deliveries (Go: whole run about 3 s)
curl -i -u user1:crixcrax1 -X POST 'http://10.107.201.25:8080/run?user-count=128&timeout=PT5M'

# ~48k deliveries (Go: P99 about 496 ms)
curl -i -u user1:crixcrax1 -X POST 'http://10.107.201.25:8080/run?user-count=256&timeout=PT5M'

# ~195k deliveries (Go: P99 about 13 s, with 16 app instances)
curl -i -u user1:crixcrax1 -X POST 'http://10.107.201.25:8080/run?user-count=512&timeout=PT5M'

# ~780k deliveries (Go: P99 14.7 s Postgres / 16 s Valkey)
curl -i -u user1:crixcrax1 -X POST 'http://10.107.201.25:8080/run?user-count=1024&timeout=PT5M'
```

- `timeout` accepts both ISO-8601 (`PT5M`) and Go-style (`5m`) durations.
- The Go 512 and 1024 runs needed 16 app instances to avoid running out of ephemeral ports.
- Select the new run in the dashboard's "Run ID" dropdown: the panels filter on `runId`.

## 4. First Java result: user-count=128, P99 shown as 7683 ms

Run `87e18088`, 12,385 deliveries, none failed. 7683 ms is an interpolation artifact of the 4000-8000 ms
bucket: the slowest delivery took 4320 ms, the mean was 2661 ms, and the whole run drained in 4.32 s.
Still slower than the Go 128-user run (about 3 s in total).

**Cause: queueing in the e2e app, not HTTP/1.1 and not the gateway.**

- `MessageSender` sends through one 4-thread pool shared by the whole app. Go starts 4 workers per
  message, so up to 128 x 4 = 512 concurrent pushes, over 3 app replicas.
- The gateway never had more than 4 pushes in progress at once (from its logs).
- A delivery's duration is therefore mostly the time it waited for one of those 4 threads; the slowest
  delivery took as long as the whole run.
- The gateway's push handler took 0.1-0.3 ms (median); send-lock waits totalled 14 ms.
- HTTP/1.1 pooling works: the app pod opened 10 TCP connections in its whole life, for 12,439 pushes.
- Throughput rose from about 1,550/s to 3,700/s during the run, which looks like JVM warm-up.

Sending from the driver is equivalent to Go: one message per request by default, sent in parallel, with
`sentAt` stamped right before each request.

Other differences from the Go setup, effect not measured:

- 1 app replica here, 3 in the Go runs for 128 and 256 users. Both have 1 gateway replica.
- 500M pod memory limit, so a 126 MB heap and SerialGC.
- DEBUG JSON logging of every push in the app and the gateway.

Whether HTTP/1.1 becomes a limit once the app really sends concurrently is still open:
see [the plan](e2e-http1-vs-http2-plan.md).

## 5. The same run with the push metrics added (cold JVM)

Run `98e0f93f`, 2026-12-19 19:57, `user-count=128`: 12,559 deliveries, none failed. First run after
redeploying the gateway and the app, so on cold JVMs. 1 replica of each, Valkey tracking, the 4-thread
cap still in place.

Delivery duration: mean 2791 ms, max 4436 ms (the dashboard's P99 reads 7742 ms: interpolated, as in
section 4).

| Per push | Mean (ms) | Max (ms) |
|---|---|---|
| Queued in the app | 2599 | 4076 |
| Tracker lookup | 0.29 | 39 |
| HTTP round trip | 0.95 | 77 |
| - gateway handler | 0.32 | 55 |
| - HTTP overhead (round trip minus handler) | 0.63 | - |
| Send-lock wait (within the handler) | 0.002 | 6 |

| | App | Gateway |
|---|---|---|
| Pushes in flight, mean / peak | 2.6 / 4 | 2.2 / 4 |
| TCP connections opened, outbound / inbound | 4 / 231 | 103 / 132 |
| Sockets in TIME_WAIT, peak | 4 | 168 |

Conclusions:

- **Queueing in the app is the delay**: 93% of the mean delivery duration, now measured rather than
  inferred from logs. The peak of 4 pushes in flight is the 4-thread cap.
- About 190 ms of the mean delivery duration is in none of these metrics. It falls outside the push
  itself, e.g. in the driver's request to the app before the sends are queued.
- **HTTP connections are reused**: the app opened 4 TCP connections for 12,559 pushes.
- **TIME_WAIT is far from any limit.** The peaks came about 35 s after the run, which fits the JDK
  `HttpClient` closing idle connections after 30 s (not verified): the app's 4 sockets and 103 of the
  gateway's 168 match the outbound connections each had opened.
- **HTTP overhead is the largest measured part of a push**, and with only 4 threads it helps set how fast
  the queue moves. It is no evidence against HTTP/1.1 yet: it includes Tomcat's own request processing,
  on a cold JVM.
