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
- The 128- and 256-user results date from January 2026, so they were measured over HTTP/1.1: HTTP/2 support came
  on 2026-04-12. The 1024-user results are from 2026-04-25; `DONE.md` doesn't say whether HTTP/2 was on.
- The 3 s for 128 users covers the whole run, including connecting. It can't be compared with the drain times below,
  which only cover the sending.
- **Go's delivery duration, and so its P99, can't be compared with Java's: the clock starts at different moments.**
  In Go, the app resets `sentAt` just before each push (`messaging.go`), so the time spent waiting for a free worker
  is left out. In Java, only the driver sets it, before it calls the app, so the waiting is included, and it makes
  up most of the duration (section 8: about 500 of 530 ms). Part of the P99 gap that started this investigation
  comes from that. Compare drain times instead.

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
`sentAt` stamped right before each request. The Go app then resets `sentAt` before each push, the Java app doesn't:
see the notes in section 2.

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

- **Removing the cap made things worse**: the drain time rose from about 1.5 s to 3.3-4.6 s. The cap had kept the
  app and the gateway out of a worse bottleneck. (First read as "the cap was not what limited throughput". That
  was too strong: with a larger heap, removing it does help, see section 9.)
- **That bottleneck is probably garbage collection**, with the heaps nearly full. A full collection stops the
  whole process, and a push stalls whenever either side is paused. Run by run, the two sides' pauses add up to
  roughly the drain time, and the run with the fewest (5) was the fastest. Confirmed with a larger heap, see section 7.
- **CPU is not the limit**: the app and the gateway used about 10 CPU-seconds in run 7, on 16 cores.
- **Nothing points at HTTP/1.1 itself**: the tracker lookup doesn't use HTTP, and it slowed down at least 50-fold
  too. An indirect effect is possible: HTTP/1.1 needs one TCP connection per push in flight, and each takes heap.
  How much is not measured.

## 7. The same limit with a 1 GB heap: garbage collection confirmed

Seven runs of `user-count=128` on 2026-12-19, with the code of section 6. Only the memory of the gateway and the
app changed: a 2 GiB pod limit and `-XX:+UseSerialGC -Xmx1g`, set with `kubectl`, not in the k8s files. The
driver kept its 126 MB heap.

| # | Run | Started | Deliveries | Missed | Delivery mean (ms) | Delivery max (ms) | Drain time (s) | Pushes/s |
|---|---|---|---|---|---|---|---|---|
| 1 | `c0d5d782` | 22:02 | 12,113 | 0 | 1971 | 3247 | 2.93 | 4,132 |
| 2 | `eeb4b185` | 22:04 | 11,908 | 0 | 974 | 1653 | 1.58 | 7,527 |
| 3 | `b7b30323` | 22:06 | 11,884 | 0 | 528 | 1056 | 1.01 | 11,761 |
| 4 | `9681b19a` | 22:08 | 12,060 | 0 | 549 | 912 | 0.88 | 13,722 |
| 5 | `9e15cc24` | 22:10 | 11,984 | 0 | 837 | 1570 | 1.54 | 7,760 |
| 6 | `71e3a723` | 22:12 | 11,984 | 0 | 633 | 1187 | 1.13 | 10,603 |
| 7 | `496e80e9` | 22:14 | 12,303 | 0 | 659 | 1139 | 0.95 | 12,926 |

Mean time per push (ms), the slowest HTTP round trip (ms), and garbage collection pauses per run:

| # | Queued in the app | Tracker lookup | HTTP round trip | - gateway handler | - HTTP overhead | Slowest round trip | GC, app + gateway (s) |
|---|---|---|---|---|---|---|---|
| 1 | 1746 | 16.6 | 97 | 16 | 81 | 1287 | 1.46 + 0.69 |
| 2 | 695 | 2.4 | 48 | 30 | 18 | 254 | 0.17 + 0.60 |
| 3 | 477 | 1.7 | 33 | 14 | 19 | 1013 | 0.22 + 0.14 |
| 4 | 515 | 2.4 | 31 | 22 | 9 | 210 | 0.11 + 0.20 |
| 5 | 591 | 2.1 | 32 | 8 | 24 | 1070 | 0.23 + 0.08 |
| 6 | 390 | 2.1 | 23 | 14 | 10 | 193 | 0.15 + 0.21 |
| 7 | 616 | 3.8 | 31 | 18 | 12 | 169 | 0.27 + 0.22 |

From run 3 on, the app and the gateway had at most one full collection each per run. Pushes in flight peaked at
412-512 in the app, which opened as many TCP connections per run; its sockets in TIME_WAIT peaked at 420-512.

Listen-queue counters (`/proc/net/netstat`), read once after run 7, so totals since the pods started:

| | Gateway | App |
|---|---|---|
| `ListenOverflows` | 421 | 89 |
| `TCPSynRetrans` | 0 | 317 |

Conclusions:

- **Garbage collection was the bottleneck of section 6.** With it out of the way, the drain time of runs 5-7 fell
  from 3.3-4.4 s to 0.95-1.54 s, and nothing was missed.
- **This does not show that removing the cap helps.** Against the baseline of section 5 (1.5-1.6 s), both the cap
  and the heap changed. Section 9 measures the old cap with a 1 GB heap.
- **Bursts of new connections overflow the gateway's accept queue.** Tomcat's `acceptCount` is not set, so its
  default of 100 applies, while the app opens 412-512 connections almost at once. The first retry comes after
  about 1 s, which fits the slowest round trips of runs 1, 3 and 5 (1.0-1.3 s, against 0.17-0.25 s in the others).
  The link to those runs is inferred: the counters are not per run. The app's own queue overflowed too, probably
  with the driver's bulk requests.
- **This is where HTTP/1.1 matters so far**: it needs one TCP connection per push in flight, which HTTP/2 could
  multiplex over a few. A longer accept queue may be enough to fix it.

## 8. A longer accept queue: no more connection retries

Seven runs of `user-count=128` on 2026-12-19, after redeploying the gateway and the app at `a1839a6`: Tomcat's
`acceptCount` is 1024 instead of 100. Everything else as in section 7.

| # | Run | Started | Deliveries | Missed | Delivery mean (ms) | Delivery max (ms) | Drain time (s) | Pushes/s |
|---|---|---|---|---|---|---|---|---|
| 1 | `575b3e88` | 22:27 | 12,196 | 0 | 1991 | 3386 | 3.10 | 3,934 |
| 2 | `6f58774d` | 22:29 | 12,151 | 0 | 894 | 1424 | 1.36 | 8,950 |
| 3 | `41f69f88` | 22:31 | 12,028 | 0 | 558 | 1093 | 1.07 | 11,217 |
| 4 | `00e3a536` | 22:33 | 12,411 | 0 | 470 | 863 | 0.84 | 14,760 |
| 5 | `24a99ee0` | 22:35 | 12,384 | 0 | 586 | 1132 | 1.09 | 11,327 |
| 6 | `c660e23c` | 22:37 | 12,090 | 0 | 462 | 959 | 0.93 | 12,933 |
| 7 | `72c24310` | 22:39 | 12,096 | 0 | 537 | 917 | 0.88 | 13,690 |

Mean time per push (ms), the slowest HTTP round trip (ms), and garbage collection pauses per run:

| # | Queued in the app | Tracker lookup | HTTP round trip | - gateway handler | - HTTP overhead | Slowest round trip | GC, app + gateway (s) |
|---|---|---|---|---|---|---|---|
| 1 | 1823 | 17.6 | 104 | 31 | 73 | 499 | 1.46 + 0.91 |
| 2 | 823 | 2.8 | 50 | 27 | 22 | 379 | 0.28 + 0.45 |
| 3 | 521 | 2.1 | 38 | 20 | 18 | 395 | 0.30 + 0.23 |
| 4 | 419 | 1.5 | 28 | 17 | 11 | 128 | 0.20 + 0.13 |
| 5 | 544 | 4.8 | 34 | 19 | 15 | 211 | 0.27 + 0.24 |
| 6 | 426 | 1.3 | 29 | 18 | 11 | 162 | 0.25 + 0.14 |
| 7 | 502 | 1.6 | 32 | 20 | 12 | 239 | 0.17 + 0.22 |

`ListenOverflows` and `TCPSynRetrans` stayed at 0 in both pods through all seven runs, although the app still
opened 512 connections in each and reached 512 pushes in flight.

Conclusions:

- **The accept queue was the cause of the 1 s round trips**: neither they nor the retries came back.
- **The gain is mostly consistency**: the fastest run is about as fast as in section 7 (0.84 s against 0.88 s), but
  the drain time of runs 5-7 is now 0.88-1.09 s instead of 0.95-1.54 s.
- **Against the baseline of section 5, the drain is about 40% shorter.** Whether that comes from removing the cap
  or from the larger heap is answered in section 9.

## 9. The old cap with a 1 GB heap: both changes helped

Seven runs of `user-count=128` on 2026-12-19, with the app built from the local throwaway branch `old-cap`
(`df65746`): 4 sends at a time for the whole app, as in section 5, but with the 1 GB heap and the longer accept
queue of section 8. Both pods started cold.

| # | Run | Started | Deliveries | Missed | Delivery mean (ms) | Delivery max (ms) | Drain time (s) | Pushes/s |
|---|---|---|---|---|---|---|---|---|
| 1 | `3b03d482` | 22:45 | 12,078 | 0 | 2427 | 3788 | 3.65 | 3,312 |
| 2 | `881af486` | 22:47 | 11,832 | 0 | 1097 | 1777 | 1.74 | 6,810 |
| 3 | `faf1a0a7` | 22:49 | 11,888 | 0 | 849 | 1509 | 1.42 | 8,355 |
| 4 | `6af9b859` | 22:51 | 12,369 | 0 | 753 | 1395 | 1.37 | 9,016 |
| 5 | `0d6d9152` | 22:53 | 11,876 | 0 | 731 | 1327 | 1.30 | 9,113 |
| 6 | `6b95aa3d` | 22:55 | 12,119 | 0 | 765 | 1443 | 1.42 | 8,520 |
| 7 | `5d22338d` | 22:57 | 12,134 | 0 | 763 | 1358 | 1.34 | 9,070 |

Per push, runs 5-7: queued in the app 715-755 ms, tracker lookup 0.10 ms, HTTP round trip 0.31-0.35 ms, of which
gateway handler 0.11-0.14 ms and HTTP overhead 0.19-0.21 ms. At most 4 pushes in flight, over 4 new TCP
connections per run. GC pauses (app + gateway) 0.12-0.20 s per run. No listen-queue overflows or retries.

Averages of runs 5-7:

| | Section | Drain time (s) | Pushes/s |
|---|---|---|---|
| Old cap, 126 MB heap | 5 | 1.56 | 7,790 |
| Old cap, 1 GB heap | 9 | 1.35 | 8,901 |
| 4 per message, 1 GB heap | 8 | 0.97 | 12,650 |

Conclusions:

- **Both changes helped.** The larger heap accounts for about a third of the shorter drain, removing the cap for
  the rest.
- **Removing the cap only pays off with enough heap**: with 126 MB, it made the drain 2.5 times as long.
- **Something else limits throughput now.** With up to 128 times as many pushes in flight, throughput is only
  about 1.4 times as high, and the HTTP round trip takes about 100 times as long. Where that limit is, these
  numbers don't show.

## 10. The sweep: 1, 4 and 16 sends at a time per message

Two more rounds of seven runs of `user-count=128` on 2026-12-19, with `main` as in section 8 (1 GB heap,
`acceptCount` 1024) and a limit of 1, then 16, instead of 4. Both pods started cold for each round. Nothing was
missed in any run.

Limit of 1:

| # | Run | Started | Deliveries | Delivery mean (ms) | Delivery max (ms) | Drain time (s) | Pushes/s | HTTP round trip (ms) | - gateway handler | - HTTP overhead |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | `425e8e45` | 23:06 | 12,187 | 1922 | 3244 | 3.01 | 4,054 | 22.6 | 5.3 | 17.3 |
| 2 | `ce51a75a` | 23:08 | 12,028 | 975 | 1561 | 1.50 | 8,041 | 12.8 | 4.0 | 8.8 |
| 3 | `a7eddf60` | 23:10 | 12,222 | 590 | 1096 | 1.02 | 11,998 | 8.6 | 4.2 | 4.4 |
| 4 | `efe4d532` | 23:12 | 12,215 | 598 | 999 | 0.99 | 12,395 | 6.5 | 3.0 | 3.5 |
| 5 | `8a1cab32` | 23:14 | 12,356 | 541 | 987 | 0.92 | 13,428 | 7.6 | 3.1 | 4.5 |
| 6 | `6f49cb0d` | 23:16 | 11,934 | 418 | 787 | 0.73 | 16,284 | 6.0 | 3.0 | 3.1 |
| 7 | `5320b7ad` | 23:18 | 12,649 | 535 | 963 | 0.95 | 13,352 | 7.6 | 3.0 | 4.5 |

Limit of 16:

| # | Run | Started | Deliveries | Delivery mean (ms) | Delivery max (ms) | Drain time (s) | Pushes/s | HTTP round trip (ms) | - gateway handler | - HTTP overhead |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | `ab93fe4f` | 23:26 | 12,205 | 2164 | 3777 | 3.16 | 3,860 | 480 | 72 | 408 |
| 2 | `ea711068` | 23:28 | 12,334 | 909 | 1744 | 1.70 | 7,260 | 231 | 110 | 121 |
| 3 | `e4f4a962` | 23:30 | 12,357 | 798 | 1435 | 1.39 | 8,863 | 162 | 84 | 79 |
| 4 | `abc15e33` | 23:32 | 11,879 | 778 | 1438 | 1.20 | 9,917 | 151 | 59 | 91 |
| 5 | `38521329` | 23:34 | 11,956 | 722 | 1334 | 1.24 | 9,612 | 162 | 68 | 94 |
| 6 | `e7ae5ac9` | 23:36 | 12,197 | 643 | 1219 | 1.15 | 10,607 | 150 | 63 | 88 |
| 7 | `068df1f0` | 23:38 | 11,839 | 765 | 1326 | 1.30 | 9,098 | 174 | 46 | 129 |

Averages of runs 5-7:

| | 4 for the whole app (section 9) | 1 per message | 4 per message (section 8) | 16 per message |
|---|---|---|---|---|
| Pushes in flight, peak | 4 | 128 | 512 | 2,048 |
| New TCP connections per run | 4 | 120-128 | 512 | 2,048 |
| Drain time (s) | 1.35 | 0.87 | 0.97 | 1.23 |
| Pushes/s | 8,901 | 14,355 | 12,650 | 9,772 |
| HTTP round trip (ms) | 0.3 | 7 | 32 | 162 |
| - gateway handler (ms) | 0.1 | 3 | 19 | 59 |
| - HTTP overhead (ms) | 0.2 | 4 | 13 | 103 |

With a limit of 16, the gateway's accept queue overflowed in five of the seven runs, all but 1 and 3. In runs 5-7
the app had to retry 306, 342 and 469 connection attempts, and the slowest round trip took 1.1-1.2 s. With a limit
of 1 there were no overflows and no retries.

Conclusions:

- **1 and 4 per message are about equally fast**: 1 is 10% faster on average, but the runs overlap. Beyond 128
  pushes in flight, more concurrency only adds waiting.
- **16 per message is slower.** A burst of 2,048 new connections overflows even an accept queue of 1024.
- **HTTP/1.1 hurts at 16, but it is not what made the original runs slow.** That was the cap for the whole app,
  the small heap and the JVM's warm-up.
- **What limits throughput at 1 and 4 is still open.** One suspect is logging, not tested yet (the main one is now
  garbage collection, see section 12): the gateway
  wrote about 50,000 DEBUG lines for the 11,839 pushes of the last run, all through one synchronous console
  appender. See [its own draft](gateway-debug-logging-cost.md).

## 11. The Go version over HTTP/2 and HTTP/1.1: the small connection pool was the problem

Six rounds on 2026-12-20, on the same laptop and under the same conditions as the Java runs: one app replica, one
gateway, Valkey, 4 sends at a time per message, debug logging. Memory limits: 1 GiB for the gateway, 500 MB for
the app. The Java version was scaled down to zero. No run had errors, retries or listen-queue overflows.

- **HTTP/2**: `HTTP2=true` in all three parts.
- **HTTP/1.1, pool of 16**: `HTTP2=false`, otherwise unchanged. The app keeps at most 16 idle connections to the
  gateway (`MaxIdleConnsPerHost` in `messaging.go`).
- **HTTP/1.1, pool of 1024**: the same, with `MaxIdleConnsPerHost` and `MaxIdleConns` at 1024 (local throwaway
  branch `larger-pool`, `fa4b696`).

Averages without each round's first run; the TIME_WAIT figures are the highest peak in those runs:

| | HTTP/2 | HTTP/1.1, pool of 16 | HTTP/1.1, pool of 1024 |
|---|---|---|---|
| **128 users**: drain time (s) | 0.76 | 0.84 | 0.76 |
| Pushes/s | 15,878 | 14,684 | 16,285 |
| New connections per run | 1 | 5,932 | 514 |
| TIME_WAIT, app | 0 | 6,050 | 176 |
| TIME_WAIT, gateway | 0 | 264 | 729 |
| **256 users**: drain time (s) | 2.74 | 4.24 | 2.51 |
| Pushes/s | 18,028 | 11,502 | 19,448 |
| New connections per run | 1 | 25,313 | 1,029 |
| TIME_WAIT, app | 0 | 26,494 | 270 |
| TIME_WAIT, gateway | 0 | 511 | 1,345 |

Conclusions:

- **The small pool caused the TIME_WAIT sockets, not HTTP/1.1.** Every connection beyond the 16 idle ones was closed
  after use, about one for every two pushes. With a pool that fits the load, they are reused.
- **At 256 users, the app nearly ran out of ports**: up to 26,494 sockets in TIME_WAIT, out of 28,232 outgoing ports
  per pod. It also lost 36% of its speed. Both problems disappear with the larger pool.
- **With the larger pool, HTTP/1.1 is at least as fast as HTTP/2.** The 8% lead at 256 users is small.
- **The pool has to fit the load**: 4 connections per user, divided by the number of app replicas. HTTP/2 needs no
  such setting.
- **Go hardly needs warming up**: its first run is about 10% slower at most. Four runs per round are enough.

<details><summary>All runs</summary>

| Round | # | Run | Started | Pushes | Drain time (s) | Pushes/s | New connections | TIME_WAIT, app | TIME_WAIT, gateway |
|---|---|---|---|---|---|---|---|---|---|
| HTTP/2, 128 | 1 | `df03a9c3` | 11:28 | 12,230 | 0.83 | 14,810 | 1 | 0 | 0 |
| HTTP/2, 128 | 2 | `3b5bd458` | 11:31 | 12,034 | 0.75 | 16,135 | 1 | 0 | 0 |
| HTTP/2, 128 | 3 | `4d08b5ef` | 11:33 | 12,243 | 0.75 | 16,327 | 1 | 0 | 0 |
| HTTP/2, 128 | 4 | `29fd839c` | 11:35 | 11,969 | 0.75 | 16,019 | 1 | 0 | 0 |
| HTTP/2, 128 | 5 | `c1a9585e` | 11:37 | 11,990 | 0.74 | 16,185 | 1 | 0 | 0 |
| HTTP/2, 128 | 6 | `bceb78e8` | 11:39 | 11,558 | 0.79 | 14,712 | 1 | 0 | 0 |
| HTTP/2, 128 | 7 | `ff9b45d2` | 11:41 | 12,360 | 0.78 | 15,888 | 1 | 0 | 0 |
| HTTP/2, 256 | 1 | `103e7e1a` | 11:43 | 49,499 | 2.81 | 17,624 | 3 | 0 | 0 |
| HTTP/2, 256 | 2 | `61c3f390` | 11:45 | 50,426 | 2.72 | 18,508 | 1 | 0 | 0 |
| HTTP/2, 256 | 3 | `9585de60` | 11:47 | 47,756 | 2.76 | 17,318 | 1 | 0 | 0 |
| HTTP/2, 256 | 4 | `0f97ed13` | 11:49 | 49,762 | 2.67 | 18,669 | 1 | 0 | 0 |
| HTTP/2, 256 | 5 | `eba24e46` | 11:51 | 49,153 | 2.51 | 19,574 | 1 | 0 | 0 |
| HTTP/2, 256 | 6 | `22f10bdf` | 11:53 | 49,489 | 2.83 | 17,477 | 1 | 0 | 0 |
| HTTP/2, 256 | 7 | `e9c39cf9` | 11:55 | 48,823 | 2.94 | 16,625 | 1 | 0 | 0 |
| pool of 16, 128 | 1 | `9bd6207a` | 11:59 | 11,938 | 0.83 | 14,335 | 5,937 | 5,907 | 250 |
| pool of 16, 128 | 2 | `9c1aff84` | 12:01 | 12,310 | 0.84 | 14,638 | 5,825 | 5,827 | 253 |
| pool of 16, 128 | 3 | `539fc34f` | 12:03 | 12,384 | 0.85 | 14,550 | 5,913 | 5,913 | 264 |
| pool of 16, 128 | 4 | `dc5d0ac5` | 12:05 | 12,544 | 0.84 | 14,864 | 6,058 | 6,050 | 259 |
| pool of 16, 256 | 1 | `82cd9aea` | 12:07 | 48,218 | 4.19 | 11,518 | 24,866 | 24,833 | 507 |
| pool of 16, 256 | 2 | `7e6f69b1` | 12:09 | 49,961 | 4.47 | 11,171 | 26,513 | 26,494 | 504 |
| pool of 16, 256 | 3 | `fcaea28b` | 12:11 | 48,097 | 4.20 | 11,454 | 25,232 | 25,207 | 511 |
| pool of 16, 256 | 4 | `7959c771` | 12:14 | 48,219 | 4.06 | 11,881 | 24,195 | 24,192 | 505 |
| pool of 1024, 128 | 1 | `44fb70e7` | 12:42 | 11,867 | 0.72 | 16,444 | 601 | 142 | 479 |
| pool of 1024, 128 | 2 | `dd47525a` | 12:44 | 12,447 | 0.80 | 15,548 | 513 | 176 | 729 |
| pool of 1024, 128 | 3 | `6b231654` | 12:46 | 12,316 | 0.73 | 16,952 | 517 | 176 | 549 |
| pool of 1024, 128 | 4 | `7ed45a7a` | 12:48 | 12,208 | 0.75 | 16,355 | 513 | 120 | 675 |
| pool of 1024, 256 | 1 | `da0e494b` | 12:50 | 48,984 | 2.54 | 19,301 | 1,025 | 215 | 892 |
| pool of 1024, 256 | 2 | `b4e51dbe` | 12:52 | 47,887 | 2.47 | 19,401 | 1,035 | 270 | 1,345 |
| pool of 1024, 256 | 3 | `055f86d0` | 12:54 | 49,410 | 2.52 | 19,609 | 1,025 | 270 | 1,132 |
| pool of 1024, 256 | 4 | `0318a51a` | 12:56 | 48,976 | 2.53 | 19,334 | 1,028 | 257 | 1,305 |

</details>

## 12. Java at 256 users: the gap to Go widens, and garbage collection is a likely reason

> **Note:** these rounds used SerialGC, which is not the JVM's default for pods of this size, while Go used its
> default. With G1 the gap is much smaller, see [section 13](#13-g1-instead-of-serialgc-20-39-faster-and-closer-to-go).

Two rounds on 2026-12-20, with the setup of section 8 (4 sends at a time per message, 1 GB heap, `acceptCount`
1024): seven runs at 128 users to warm up, then four at 256. Nothing was missed, and there were no errors, retries or
overflows. The app opened 4 connections per user in each run (512 and 1,024), all of them in TIME_WAIT later on.

Java against Go over HTTP/1.1 with the larger pool (Java at 128 users: runs 5-7; the others: without the first run):

| | Java | Go | Java slower by |
|---|---|---|---|
| **128 users**: drain time (s) | 0.95 | 0.76 | |
| Pushes/s | 12,744 | 16,285 | 22% |
| **256 users**: drain time (s) | 4.39 | 2.51 | |
| Pushes/s | 11,115 | 19,448 | 43% |

Where the time goes in Java, averages of the same runs:

| | 128 users | 256 users |
|---|---|---|
| GC pauses, app + gateway (s) | 0.23 + 0.18 = 0.41 | 1.39 + 0.92 = 2.31 |
| As a share of the drain time | 44% | 53% |
| Major collections per run, app + gateway | 1-2 | 7-8 |

The GC figures cover 25 s around each run, so a little of it falls outside the drain, and pauses of the two processes
can overlap. The shares are upper bounds.

Conclusions:

- **HTTP/1.1 as such does not explain the gap between Java and Go**: Go is faster over the same protocol, with as many
  connections.
- **Garbage collection is now the main suspect**, ahead of logging. SerialGC stops the whole process for every
  collection, and a push stalls when either side is paused; Go collects mostly while the program runs. To test it, try
  another collector (G1, ZGC) with the same heap. Not tested yet.
- **256 users is close to what the Java driver can take**: the slowest deliveries took 4.3-4.6 s, and it gives each
  bulk call 5 s.

<details><summary>All runs</summary>

| Round | # | Run | Started | Pushes | Drain time (s) | Pushes/s | New connections | TIME_WAIT, app | TIME_WAIT, gateway |
|---|---|---|---|---|---|---|---|---|---|
| 128 | 1 | `645ab4c0` | 13:34 | 11,600 | 3.33 | 3,484 | 512 | 512 | 213 |
| 128 | 2 | `9867458b` | 13:36 | 12,227 | 1.58 | 7,730 | 512 | 512 | 200 |
| 128 | 3 | `1fbd4aa0` | 13:38 | 12,247 | 1.03 | 11,858 | 512 | 512 | 140 |
| 128 | 4 | `8b69d4e4` | 13:40 | 11,922 | 0.82 | 14,549 | 512 | 512 | 228 |
| 128 | 5 | `3f45feca` | 13:42 | 11,984 | 0.92 | 12,973 | 512 | 512 | 218 |
| 128 | 6 | `33e16fa6` | 13:44 | 12,089 | 1.03 | 11,703 | 512 | 512 | 218 |
| 128 | 7 | `27598ddf` | 13:46 | 12,036 | 0.89 | 13,555 | 512 | 512 | 215 |
| 256 | 1 | `cbb61f6d` | 13:48 | 49,364 | 4.27 | 11,565 | 1,024 | 1,024 | 448 |
| 256 | 2 | `50b6bd54` | 13:50 | 49,547 | 4.59 | 10,795 | 1,024 | 1,024 | 401 |
| 256 | 3 | `63bf22ab` | 13:52 | 48,741 | 4.29 | 11,368 | 1,024 | 1,024 | 370 |
| 256 | 4 | `0dab2910` | 13:54 | 47,955 | 4.29 | 11,183 | 1,024 | 1,024 | 403 |

</details>

## 13. G1 instead of SerialGC: 20-39% faster, and closer to Go

Two rounds on 2026-12-20, the same as in section 12 except for the collector: `-XX:+UseG1GC -Xmx1g` instead of
`-XX:+UseSerialGC -Xmx1g` in the gateway and the app. Nothing was missed, and there were no errors, retries or
overflows.

**Why G1:** SerialGC was never chosen on its merits. The JVM picks it for small pods, like our original ones with
500 MB. For the heap test (section 7) it was then fixed, to change only the heap, and it stayed. G1 is what the JVM
picks for the pods we have now (2 GiB), so it is Java's default here. Go also ran with its default GC settings
(`GOGC` 100, no memory limit), so this is the fairer comparison.

Pushes per second, averages of the warm runs:

| | SerialGC | G1 | Go, HTTP/1.1, pool of 1024 | G1 slower than Go by |
|---|---|---|---|---|
| **128 users** | 12,744 | 15,352 | 16,285 | 6% |
| **256 users** | 11,115 | 15,496 | 19,448 | 20% |

### Separating the pauses from the rest

While the app or the gateway stands still, no pushes are logged. Adding up all gaps of 10 ms or more between two
pushes therefore shows how long a run stood still, and how fast it was the rest of the time:

| | Standing still | Longest gap (ms) | Pushes/s outside the gaps |
|---|---|---|---|
| **128 users**: SerialGC | 36% | 161 | 19,843 |
| G1 | 13% | 18 | 17,570 |
| Go | 1% | 14 | 16,457 |
| **256 users**: SerialGC | 52% | 310 | 22,976 |
| G1 | 13% | 50 | 17,742 |
| Go | 0% | 12 | 19,506 |

- With SerialGC at 256 users, the gaps add up to 2.27 s per run and the GC metrics to 2.31 s, so the gaps are almost
  certainly the collections. They were not matched one by one; that would take a GC log (`-Xlog:gc`).
- With G1, the GC metrics add up to more than the gaps (0.71 s against 0.40 s at 256 users): they also count pauses
  under 10 ms, and pauses of the two processes that overlap.
- The speed outside the gaps is probably somewhat too high: while one side stands still, work can pile up for the
  other, and then goes through in a burst.

### Conclusions

- **The collector was a large part of Java's gap to Go**: it shrank from 22% to 6% at 128 users, and from 43% to 20%
  at 256.
- **The pauses are not all of it.** At 256 users, G1 is about 9% slower than Go even outside the gaps. G1 also works
  alongside the program, and that costs speed too. SerialGC was faster between its pauses.
- **The speeds measured with SerialGC (sections 5-10 and 12) should no longer be compared with Go's.** Among
  themselves they show which variant is better *with SerialGC*. That 1 and 4 sends at a time are equally fast
  (section 10) may not hold with G1. What does not depend on the collector still holds: the number of connections,
  the sockets in TIME_WAIT, and the accept-queue overflows.
- **Not looked into yet: how much garbage we create.** Less garbage means fewer collections, whichever collector is
  used. The debug logging is one candidate ([its own draft](gateway-debug-logging-cost.md)); an allocation profile
  would show where the garbage comes from.

### Which collector for production: G1, even if ParallelGC drains faster

The gateway holds the connections of many users, and every pause delays all of them at once. It should respond evenly.

| | Pauses | Good for |
|---|---|---|
| SerialGC | long: one thread does everything, and the program waits | small heaps, one CPU |
| ParallelGC | shorter, with many threads, but the program still waits for every collection, and longer as the heap grows | the most work done in total |
| **G1** | **short**: up to 18 ms in the warm runs at 128 users, up to 50 ms at 256 | a balance of both |
| ZGC | usually under 1 ms, for more CPU and memory | the shortest pauses |

Drain time measures only the total throughput, so it does not show what a long pause costs the users. A round with
ParallelGC would show how much throughput G1 costs us in exchange for its short pauses. It would not be a reason to
switch. ZGC is worth a look if G1's pauses ever turn out to be too long.

<details><summary>All runs</summary>

| Round | # | Run | Started | Pushes | Drain time (s) | Pushes/s | New connections | TIME_WAIT, app | TIME_WAIT, gateway |
|---|---|---|---|---|---|---|---|---|---|
| 128 | 1 | `c7a39c8d` | 16:27 | 12,226 | 2.32 | 5,263 | 512 | 512 | 169 |
| 128 | 2 | `b7beb484` | 16:29 | 12,889 | 1.33 | 9,661 | 512 | 512 | 187 |
| 128 | 3 | `1632cb26` | 16:31 | 12,076 | 0.87 | 13,840 | 512 | 512 | 181 |
| 128 | 4 | `0c05267b` | 16:33 | 12,042 | 0.87 | 13,850 | 512 | 512 | 177 |
| 128 | 5 | `5cd4e960` | 16:35 | 12,030 | 0.80 | 14,951 | 512 | 512 | 161 |
| 128 | 6 | `a0b0f5ad` | 16:37 | 12,006 | 0.76 | 15,774 | 512 | 512 | 205 |
| 128 | 7 | `fd621257` | 16:39 | 12,198 | 0.80 | 15,332 | 512 | 512 | 150 |
| 256 | 1 | `2f26d1c0` | 16:41 | 49,260 | 3.16 | 15,585 | 1,024 | 1,024 | 326 |
| 256 | 2 | `18c3b4eb` | 16:43 | 49,414 | 3.20 | 15,422 | 1,024 | 1,024 | 221 |
| 256 | 3 | `151a895a` | 16:45 | 47,599 | 3.09 | 15,421 | 1,024 | 1,024 | 363 |
| 256 | 4 | `58d601b7` | 16:47 | 48,510 | 3.10 | 15,646 | 1,024 | 1,024 | 497 |

</details>

## 14. Where Java's garbage comes from: mostly buffers that are used for one push

Two rounds on 2026-12-20, the same as with G1 in section 13, with Flight Recorder on in the gateway and the app
(`-XX:StartFlightRecording:settings=profile,duration=40m,filename=/tmp/run.jfr`). Runs 2-4 at 256 users were analysed.
There were no errors. Recording made the runs 7-9% slower, so their speed is not comparable.

| Allocated per push | Java | Go, HTTP/1.1, pool of 1024 |
|---|---|---|
| Gateway | 77 KB | 10 KB |
| App | 62 KB | 21 KB |

Java's figures are estimates from samples, Go's come from its runtime metrics (`gc_heap_allocs_bytes_total`).

| Share by area | Gateway | App |
|---|---|---|
| Logging | 48% | 33% |
| Tomcat | 39% | - |
| JSON, messages only | - | 28% |
| HTTP client | - | 27% |
| Our own code and the rest | 13% | 12% |

### The main causes

| Cause | Per push | Seen in the stack traces |
|---|---|---|
| The log encoder's buffers | gateway 22 KB, app 17 KB | `BufferRecycler`, `ReusableByteBuffer`, created by `ThreadLocalHolder` |
| Jackson's buffers for the messages | app 13 KB | `BufferRecycler`, from `WsgwClient.sendToConnection` |
| Tomcat's connection handlers, created again and again | gateway 15 KB | `AbstractHttp11Protocol.createProcessor` |
| Reading the message line by line | gateway 8 KB | `CoyoteReader.readLine`, from `MessageRequest.handlePush` |
| Waiting for the console | gateway 5 KB | `StackChunk`, from `OutputStreamAppender.writeBytes` |

- **Virtual threads defeat buffers that are kept per thread.** Jackson and the log encoder keep their buffers in a
  `ThreadLocal`, to reuse them for the next call. Every push runs on a new virtual thread, in the gateway and in the
  app, so each one starts with new buffers of about 8 KB and throws them away at the end.
- **Writing fewer log lines would hardly help with that.** The lines of one push share the buffers, so even a single
  line costs the full set.
- **Tomcat keeps only 200 unused connection handlers** (`processorCache`), while up to 1,024 connections are in use.
  This is the likely cause of the third row. It has not been tested.
- **Pushes queue for the console.** All log lines go through one lock. When a virtual thread has to wait, the JVM
  stores its stack on the heap (`StackChunk`). Nearly all of those in the gateway came from waiting for this lock, so
  logging costs waiting time as well as memory.

Together, the first four rows are about 60% of the gateway's garbage and half of the app's. The plan for them is in
[the logging draft](gateway-debug-logging-cost.md#plan-less-garbage). How much faster Java gets without this garbage
has to be measured.

### How it was measured

Flight Recorder samples single allocations (`jdk.ObjectAllocationSample`), each with the class, the stack trace, and
the number of bytes the thread has allocated since its last sample. The areas come from the package names in the stack
trace: it counts as logging if Logback, SLF4J or the Logstash encoder appear anywhere in it, otherwise as the area
closest to the allocation. There were about 3,600 samples per process, so shares around 1% mean nothing.

## 15. Logging from a background thread: Java is faster than Go

Two rounds on 2026-12-20, the same as with G1 in section 13, with two changes to the code:
- The gateway and the app write their logs from a background thread (`33b079c`). This is the one expected to matter.
- The gateway reads a message in one go, instead of line by line (`188b45d`, `31b6e1a`).

Nothing was missed, and there were no errors, retries or overflows. Pushes per second, averages of the warm runs:

| | Java before (G1) | Java now | Go, HTTP/1.1, pool of 1024 | Java now against Go |
|---|---|---|---|---|
| **128 users** | 15,352 | 23,654 | 16,285 | 45% faster |
| **256 users** | 15,496 | 24,281 | 19,448 | 25% faster |

**Checked independently.** These speeds are calculated from the app's log lines, and the logging is what changed. The
driver measures with its own clock, and agrees. It also counted as many deliveries as there were log lines.

| Slowest delivery, measured by the driver | Before | Now |
|---|---|---|
| 128 users | 0.82 s | 0.55 s |
| 256 users | 3.21 s | 2.07 s |

Standing still, as in section 13:

| | Before | Now | Pushes/s outside the gaps, before | Now |
|---|---|---|---|---|
| 128 users | 13% | 3% | 17,570 | 24,470 |
| 256 users | 13% | 7% | 17,742 | 26,000 |

### Conclusions

- **Logging was what limited Java's throughput**, the way it was written: every push waited for the console, and created
  new buffers for the log encoder. All lines are still logged.
- **Waiting for the console probably cost more than the garbage.** The pauses got shorter, but the pushes are also
  about 40% faster between them. These rounds don't separate the two effects.
- **It also explains why throughput levelled off** whatever the number of pushes in flight (section 10): they all shared
  the console.

### The comparison with Go is not quite even

- As far as we know, Go also writes its logs synchronously, so the same change might help there too. Not tried.
- Java has more memory: 2 GiB per pod, against 1 GiB for Go's gateway and 500 MB for its app.
- Java has to warm up. Its first run did 5,799 pushes/s, and only from the third did it overtake Go. Go is fast from the
  start.

<details><summary>All runs</summary>

| Round | # | Run | Started | Pushes | Drain time (s) | Pushes/s | New connections | TIME_WAIT, app | TIME_WAIT, gateway |
|---|---|---|---|---|---|---|---|---|---|
| 128 | 1 | `1064f9cc` | 19:56 | 12,277 | 2.12 | 5,799 | 512 | 512 | 232 |
| 128 | 2 | `8781794e` | 19:58 | 12,050 | 1.09 | 11,021 | 512 | 512 | 255 |
| 128 | 3 | `bc26b6fd` | 20:00 | 12,186 | 0.61 | 20,070 | 512 | 512 | 249 |
| 128 | 4 | `003bf3a6` | 20:02 | 12,244 | 0.63 | 19,521 | 512 | 512 | 251 |
| 128 | 5 | `023a1482` | 20:04 | 12,062 | 0.50 | 24,336 | 512 | 512 | 244 |
| 128 | 6 | `19ca48af` | 20:06 | 12,149 | 0.52 | 23,579 | 512 | 512 | 255 |
| 128 | 7 | `6fd76f95` | 20:08 | 11,944 | 0.52 | 23,046 | 512 | 512 | 252 |
| 256 | 1 | `78ddae3a` | 20:10 | 48,550 | 2.47 | 19,643 | 1,024 | 1,024 | 508 |
| 256 | 2 | `b7e2d586` | 20:12 | 48,728 | 2.16 | 22,589 | 1,024 | 1,024 | 500 |
| 256 | 3 | `bfdcd9f5` | 20:14 | 49,418 | 1.97 | 25,051 | 1,024 | 1,024 | 508 |
| 256 | 4 | `208fb12f` | 20:16 | 48,647 | 1.93 | 25,202 | 1,024 | 1,024 | 503 |

</details>

## 16. Handlers and buffers for virtual threads, and logging in Go

### The rounds: nothing slower
Two rounds on 2026-12-20, as in section 15, with steps 3 and 4 of the
[plan against garbage](gateway-debug-logging-cost.md#plan-less-garbage):
- The gateway keeps all of Tomcat's request handlers (`8c909b1`). Tomcat keeps 200 by default, as many as its platform
  threads. With virtual threads and 1,024 requests at a time, a small Tomcat created 24,011 handlers for 30,720
  requests. With no limit, it created 1,024.
- The app shares Jackson's buffers between threads (`4a5010a`).

Nothing was missed, and there were no errors, retries or overflows. Pushes per second, averages of the warm runs:

| | Logging only (section 15) | With both changes |
|---|---|---|
| **128 users** | 23,654 | 23,601 |
| **256 users** | 24,281 | 25,420 (+5%) |

The gain at 256 users came without fewer pauses, so it may be noise. What counts here is that nothing got slower.

### Does logging slow Go down too?
A benchmark on the laptop, outside the cluster: 50,000 pushes, 1,024 at a time, 4 debug lines each, with the fields of
each gateway's real lines (294 bytes per line in Go, 282 in Java). Output went through a pipe into a file, as in a pod.
Medians of three runs:

| Lines per second | Go (zerolog) | Java (Logback) |
|---|---|---|
| Synchronous, as Go logs now | 760,000 | 296,000 |
| From a background thread | 960,000 (+26%) | 452,000 (+53%) |
| Debug lines switched off | 8,500,000 | 4,300,000 |

| Garbage per push | Go | Java |
|---|---|---|
| Synchronous | 0.8 KB | 26.4 KB |
| From a background thread | 2.0 KB, for the copy into the queue | 8.4 KB |

Into `/dev/null` instead of a pipe, the background thread gained Go 13% and Java 58%.

- **Go's synchronous logging makes almost no garbage**, because zerolog keeps its buffers in a `sync.Pool`, which
  works per processor, not per goroutine. Java's equivalent, `ThreadLocal`, works per thread, which is no use with a new
  virtual thread for every push.
- **The pipe costs Go something too**: its gain from a background thread is twice as large through the pipe as into
  nothing, so goroutines wait for each other at stdout. Far less than Java did, though.
- **Expected effect in the e2e test: a few percent at most.** At 19,400 pushes/s, the Go gateway uses about a tenth of
  what its logging can manage, if it writes 4 lines per push as well (not counted). Java, at 24,000 pushes/s, used about
  a third of what its synchronous logging could manage.
- Limits: the pushes do nothing but log, `cat` reads faster than the container runtime, and the laptop has 16 cores.

A round with the Go gateway at INFO would check the expectation. It measures not logging at all: an upper limit for
a background thread. The app has to stay at DEBUG, because the pushes per second are counted from its log lines.

<details><summary>All runs</summary>

| Round | # | Run | Started | Pushes | Drain time (s) | Pushes/s | New connections | TIME_WAIT, app | TIME_WAIT, gateway |
|---|---|---|---|---|---|---|---|---|---|
| 128 | 1 | `96416fc5` | 22:04 | 11,862 | 1.86 | 6,377 | 512 | 512 | 247 |
| 128 | 2 | `c36a5f45` | 22:06 | 12,448 | 1.08 | 11,525 | 512 | 512 | 254 |
| 128 | 3 | `ad986dc8` | 22:08 | 12,141 | 0.62 | 19,480 | 512 | 512 | 253 |
| 128 | 4 | `50e55d89` | 22:10 | 12,255 | 0.57 | 21,343 | 512 | 512 | 245 |
| 128 | 5 | `8f0dcde0` | 22:12 | 11,828 | 0.49 | 24,060 | 512 | 512 | 250 |
| 128 | 6 | `0e1a4479` | 22:14 | 12,495 | 0.54 | 22,994 | 512 | 512 | 255 |
| 128 | 7 | `2559345f` | 22:16 | 12,522 | 0.53 | 23,750 | 512 | 512 | 250 |
| 256 | 1 | `b9260345` | 22:19 | 48,560 | 2.08 | 23,379 | 1,024 | 1,024 | 511 |
| 256 | 2 | `78702ce1` | 22:21 | 49,238 | 2.05 | 23,968 | 1,024 | 1,024 | 512 |
| 256 | 3 | `74a9186a` | 22:23 | 49,091 | 1.88 | 26,101 | 1,024 | 1,024 | 512 |
| 256 | 4 | `89eb7ce6` | 22:25 | 47,985 | 1.83 | 26,191 | 1,024 | 1,024 | 507 |

</details>
