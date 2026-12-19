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

## 5. Baseline with the push metrics added: seven runs after one redeploy

`user-count=128` on 2026-12-19, without redeploying in between. Run 1 was the first after redeploying the
gateway and the app, so on cold JVMs. 1 replica of each, Valkey tracking, the 4-thread cap still in place.
No delivery failed.

| # | Run | Started | Deliveries | Delivery mean (ms) | Delivery max (ms) | Drain time (s) | Pushes/s | - first / last quarter |
|---|---|---|---|---|---|---|---|---|
| 1 | `98e0f93f` | 19:57 | 12,559 | 2791 | 4436 | 4.18 | 3,002 | 1,835 / 4,373 |
| 2 | `63e9a9f9` | 20:12 | 12,526 | 1436 | 2554 | 2.54 | 4,933 | 3,721 / 6,081 |
| 3 | `d169ed80` | 21:16 | 12,239 | 974 | 1744 | 1.72 | 7,096 | 5,605 / 9,043 |
| 4 | `73b1fa1b` | 21:21 | 12,256 | 1031 | 1927 | 1.91 | 6,419 | 5,952 / 9,291 |
| 5 | `4fdb1f9e` | 21:23 | 12,233 | 942 | 1674 | 1.58 | 7,725 | 6,219 / 8,965 |
| 6 | `8fcfe817` | 21:25 | 11,739 | 838 | 1502 | 1.49 | 7,888 | 6,382 / 9,681 |
| 7 | `58990b89` | 21:27 | 12,458 | 890 | 1615 | 1.61 | 7,757 | 5,889 / 8,864 |

Drain time is from the first push's response to the last one's, in the app's log. The dashboard's P99,
interpolated, reads 7742, 3927 and then 1976-1980 ms in every run: from run 3 on it is past the maximum and
shows nothing but the bucket.

Mean time per push (ms):

| # | Queued in the app | Tracker lookup | HTTP round trip | - gateway handler | - HTTP overhead |
|---|---|---|---|---|---|
| 1 | 2599 | 0.29 | 0.95 | 0.32 | 0.63 |
| 2 | 1282 | 0.16 | 0.58 | 0.21 | 0.37 |
| 3 | 958 | 0.11 | 0.42 | 0.16 | 0.27 |
| 4 | 1009 | 0.12 | 0.47 | 0.17 | 0.30 |
| 5 | 925 | 0.10 | 0.42 | 0.15 | 0.26 |
| 6 | 832 | 0.10 | 0.39 | 0.16 | 0.23 |
| 7 | 883 | 0.10 | 0.39 | 0.17 | 0.22 |

HTTP overhead is the round trip minus the handler. The send-lock wait, part of the handler, was 0.002 ms in
run 1 and under 0.0005 ms after that.

In every run:

- pushes in flight peaked at 4, in the app and in the gateway;
- the app opened 4 TCP connections, the gateway 99-128;
- sockets in TIME_WAIT peaked at 4 in the app and 137-171 in the gateway.

Conclusions:

- **Steady state is about 7,800 pushes/s, reached by run 5.** Runs 5-7 are within about 2% of each other. Run 4 was
  slower because of a dip in its third quarter (4,616/s), not explained.
- **The cold JVM costs a factor of 2.6** in throughput. So after a redeploy, compare runs 5-7 with these
  runs 5-7, not single runs.
- **Queueing in the app is the delay**: 89-99% of the mean delivery duration, now measured rather than
  inferred from logs. The peak of 4 pushes in flight is the 4-thread cap.
- **HTTP connections are reused**: 4 TCP connections per run, for about 12,000 pushes.
- **TIME_WAIT is far from any limit.** It peaks about 35 s after each run, which fits the JDK `HttpClient`
  closing idle connections after 30 s (inferred, not verified): each time, the app's 4 sockets and the
  gateway's second batch match the outbound connections they had opened.
- **HTTP overhead is the largest measured part of a push**, 56-66% of the round trip, and with only 4 threads
  it helps set how fast the queue moves. It is no evidence against HTTP/1.1 yet: it includes Tomcat's own
  request processing.
- Part of the mean delivery duration is in none of these metrics: 190 and 150 ms in runs 1 and 2, 6-22 ms after
  that. It falls outside the push itself, e.g. in the driver's request to the app before the sends are queued.

## 6. The limit per message instead of per app: slower

Seven runs of `user-count=128` on 2026-12-19, after redeploying the gateway and the app at `8b2f87f`: at most
4 concurrent sends per message, as in Go, so up to 512 at once, instead of 4 for the whole app. Everything else
as in section 5.

| # | Run | Started | Deliveries | Missed | Delivery mean (ms) | Delivery max (ms) | Drain time (s) | Pushes/s |
|---|---|---|---|---|---|---|---|---|
| 1 | `e2e5f9fe` | 21:44 | - | - | - | - | - | - |
| 2 | `79a16320` | 21:46 | 12,279 | 2,373 | 2879 | 4995 | 14.56 | 685 |
| 3 | `36b3a7bc` | 21:48 | 12,195 | 0 | 2613 | 4727 | 4.62 | 2,639 |
| 4 | `569b5c29` | 21:50 | 12,509 | 0 | 2384 | 4472 | 4.39 | 2,852 |
| 5 | `3609fed7` | 21:52 | 11,926 | 57 | 1810 | 3360 | 3.28 | 3,615 |
| 6 | `34ce5b3c` | 21:54 | 12,154 | 0 | 2424 | 4540 | 4.44 | 2,739 |
| 7 | `04471d72` | 21:56 | 12,246 | 0 | 2222 | 4049 | 3.94 | 3,105 |

Mean time per push (ms), and garbage collection pauses per run:

| # | Queued in the app | Tracker lookup | HTTP round trip | - gateway handler | - HTTP overhead | GC, app + gateway (s) |
|---|---|---|---|---|---|---|
| 3 | 2305 | 7.6 | 161 | 62 | 100 | 2.56 + 2.54 |
| 4 | 2178 | 7.0 | 153 | 64 | 90 | 2.13 + 2.50 |
| 5 | 1685 | 5.3 | 104 | 28 | 76 | 1.76 + 1.27 |
| 6 | 2266 | 9.5 | 158 | 62 | 97 | 2.26 + 2.26 |
| 7 | 1899 | 6.7 | 132 | 58 | 74 | 1.92 + 2.14 |
| Section 5, run 7 | 883 | 0.10 | 0.39 | 0.17 | 0.22 | 0.03 + 0.29 |

The GC numbers (`jvm_gc_duration_seconds`) cover 25 s around each run. Run 7 had 24 full collections in the app
and 46 in the gateway, against 0 and 7 in the baseline's run 7. After a collection, up to 72 MB of the app's and
111 MB of the gateway's 126 MB heap were still in use (baseline: 51 and 60 MB).

Pushes in flight peaked at 508-512 in the app and in the gateway. The app opened about 512 TCP connections per
run, and its sockets in TIME_WAIT peaked at 489-512 (gateway: 168-317).

Failures:

- Run 1: 29 of 128 users failed to connect, with a 502 from the gateway. The app finished starting in that same
  second; its deployment has no readiness probe.
- Run 2: a bulk send took longer than the driver's 5 s request timeout, so the driver gave up. The app's pushes
  that timed out after 10 s fit connections that were gone by then (inferred).
- Run 5: 57 pushes failed with `HTTP/1.1 header parser received no bytes`, all within about 10 ms, a second into
  the run. Not explained.

Conclusions:

- **The cap was not what limited throughput.** Pushes did queue for it, but without it the drain time rose from
  about 1.5 s to 3.3-4.6 s. It also kept the app and the gateway out of a worse bottleneck.
- **That bottleneck is probably garbage collection**, with the heaps nearly full. A full collection stops the
  whole process, and a push stalls whenever either side is paused. Run by run, the two sides' pauses add up to
  roughly the drain time, and the run with the fewest (5) was the fastest. To be confirmed with a larger heap.
- **CPU is not the limit**: the app and the gateway used about 10 CPU-seconds in run 7, on 16 cores.
- **Nothing points at HTTP/1.1 itself**: the tracker lookup doesn't use HTTP, and it slowed down at least 50-fold
  too. An indirect effect is possible: HTTP/1.1 needs one TCP connection per push in flight, and each takes heap.
  How much is not measured.
