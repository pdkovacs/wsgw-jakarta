# Is HTTP/1.1 what makes the e2e run slow?

Plan, 2026-12-19. Background: [E2E delivery P99 vs. the Go measurements](e2e-p99-vs-go-measurements.md).

**Answer, 2026-12-20: no.** The app-wide cap, the small heap and the JVM's warm-up made the first runs slow. In the Go
version, HTTP/1.1 is at least as fast as HTTP/2 once the connection pool fits the load (step 5). Java's gap to Go
came from its garbage collector (step 6) and from the way it wrote its logs. With both changed, Java is faster than Go:
45% at 128 users, 25% at 256 ([results](e2e-p99-vs-go-measurements.md#15-logging-from-a-background-thread-java-is-faster-than-go)).

## What your 128-user run (`87e18088`) already shows
- Pooling is not the problem: the app pod has opened 10 TCP connections in its whole life, for 12,439 pushes.
- The gateway never had more than 4 pushes in progress at once, so HTTP/2 had nothing to multiplex.
- The cap is in `MessageSender.java:31`: one 4-thread pool shared by the whole app.
- Go starts 4 workers per message (`api_handlers.go`), so up to 128 x 4 = 512 at once, over 3 app replicas.
- So "delivery duration" here is mostly time spent queueing for those 4 threads: the run drained in 4.32 s, and the slowest delivery took 4.32 s.
- The gateway handler took 0.1-0.3 ms (median), and send-lock waits totalled 14 ms for the whole run.
- The dashboard's P99 of 7683 ms is interpolated inside the 4-8 s bucket; the real one is at most 4.32 s.
- Throughput more than doubled during the run (about 1,550/s to 3,700/s), which looks like JVM warm-up.

## Step 1: add the missing metrics
Done, 2026-12-19: `1df6444` (app), `e0a0b77` (gateway), `c51f36c` (TCP), `a5cc8c9` (dashboard).

- App, tagged with `runId`: time queued before a send starts, HTTP round trip per push, and pushes in progress.
- Gateway: push handler duration and pushes in progress. Round trip minus handler time is the HTTP overhead.
- Record "in progress" as a distribution at each push start: a gauge exported periodically would miss a 4 s run.
- App and gateway: TCP connections opened (cumulative) and sockets in TIME_WAIT, read from `/proc/net`. I know of no pool metrics in the JDK `HttpClient`.
- Add panels for these, and the recorded max next to P99, to the e2e dashboard.
- The tracker lookup (`e2eapp.conntrack.duration`) and send-lock wait are already measured.

## Step 2: baseline, with the 4-thread cap still in place
Done, 2026-12-19 ([results](e2e-p99-vs-go-measurements.md#5-baseline-with-the-push-metrics-added-seven-runs-after-one-redeploy)).
Three runs weren't enough: throughput levelled off at about 7,800 pushes/s by run 5. From here on, do seven runs after
each redeploy and compare runs 5-7.

- Run `user-count=128` three times without redeploying, to separate warm-up from steady state.
- Record max, mean, drain time and peak concurrent pushes, not just P99.

## Step 3: remove the cap
Done, 2026-12-19 (`8b2f87f`, [results](e2e-p99-vs-go-measurements.md#6-the-limit-per-message-instead-of-per-app-slower)).
Drain time rose instead of falling, because of garbage collection (step 3b). With a larger heap, removing the cap
does shorten it (step 3c).

- Limit to 4 concurrent sends per message, as in Go, using virtual threads and a per-message semaphore.
- Make the limit an env setting, so it can be swept without rebuilding.
- Expect drain time to fall clearly. If it doesn't, the queueing explanation is wrong and I stop there.

## Step 3b: is it garbage collection?
Done, 2026-12-19 ([results](e2e-p99-vs-go-measurements.md#7-the-same-limit-with-a-1-gb-heap-garbage-collection-confirmed)).
Yes: its pauses fell by about 90%, and drain time from 3.3-4.4 s to 0.95-1.54 s. The heap cost of a TCP connection
was not worked out. New finding: bursts of new connections overflow the gateway's accept queue.

- Change only the heap of the app and the gateway: 2 GiB pod limit, `-Xmx1g`, still SerialGC (pinned, as the JVM
  would pick G1 at that size).
- Seven runs, compare runs 5-7 with those of step 3.
- If GC is the cause, its pauses nearly vanish and drain time falls well below 3 s. If the pauses vanish but
  drain time doesn't fall, it is something else.
- In the gateway, compare the heap in use at 4 and at 512 pushes in flight: a measure of what a TCP connection
  per push costs.

## Step 3c: clear the way for the sweep
1. Put the 1 GB heap into the k8s files of the gateway and the app (2 GiB limit, `JAVA_TOOL_OPTIONS`). Done,
   2026-12-19.
2. Set `acceptCount` to 1024 in the gateway and the e2e app, then repeat the seven runs. Done, 2026-12-19
   (`a1839a6`, [results](e2e-p99-vs-go-measurements.md#8-a-longer-accept-queue-no-more-connection-retries)): no more
   overflows, retries or 1 s round trips.
3. Measure the old cap (4 for the whole app) with the 1 GB heap, to see what removing it really gained. Done,
   2026-12-19 ([results](e2e-p99-vs-go-measurements.md#9-the-old-cap-with-a-1-gb-heap-both-changes-helped)): drain
   time 1.35 s with the old cap, 0.97 s without it, so it does help. The local branch `old-cap` can go.

## Step 4: trace HTTP/1.1 under real concurrency
Done, 2026-12-19 ([results](e2e-p99-vs-go-measurements.md#10-the-sweep-1-4-and-16-sends-at-a-time-per-message)).
1 and 4 are about equally fast, 16 is slower. HTTP/1.1 hurts at 16, where the burst of 2,048 new connections
overflows the accept queue, but not at 1 or 4. Something else limits throughput there.

- Sweep the limit: 1, 4, 16 per message (up to 128, 512, 2048 concurrent pushes).
- At each step, read the split from the dashboard: queueing, tracker lookup, HTTP overhead, gateway handler.
- HTTP/1.1 is to blame only if HTTP overhead or new connections grow with concurrency while the CPU has headroom.

What does limit it is a separate question, see [the logging draft](gateway-debug-logging-cost.md).

## Step 5: HTTP/1.1 against HTTP/2 in the Go version
Done, 2026-12-20 ([Go](e2e-p99-vs-go-measurements.md#11-the-go-version-over-http2-and-http11-the-small-connection-pool-was-the-problem),
[Java at 256 users](e2e-p99-vs-go-measurements.md#12-java-at-256-users-the-gap-to-go-widens-and-garbage-collection-is-a-likely-reason)).
TIME_WAIT piled up in A (26,494 sockets at 256 users) but not in B (270): the pool was the cause, and HTTP/2 is not
needed for it. B was also at least as fast as HTTP/2, so there is no reason to try h2c in Java. Four runs per round
were enough for Go, apart from the HTTP/2 rounds, which had seven.

HTTP/2 was introduced in the Go version because of the large number of sockets in TIME_WAIT, so their number is
the main measurement here, next to speed. The Go repo already has a switch, `HTTP2`, off by default. It has to be
the same for the gateway, the app and the client.

What the code suggests, not measured: the Go app keeps at most 16 idle connections to the gateway
(`MaxIdleConnsPerHost` in `messaging.go`), while up to 512 sends run at once with 128 users. The connections beyond
16 are closed after use, and each leaves a socket in TIME_WAIT for a minute. At worst that is one per push, with
about 28,000 outgoing ports per pod: enough for 128 users (12,000 pushes), not for 256 (48,000).

Three variants:
- **HTTP/2**: `HTTP2=true`.
- **A, HTTP/1.1 as is**: `HTTP2=false`. Does the pile-up come back?
- **B, HTTP/1.1 with a larger pool**: A, with `MaxIdleConnsPerHost` and `MaxIdleConns` raised to 1024, on a
  throwaway branch. Does reusing the connections fix it without HTTP/2?

How:
- Same conditions as the Java runs: 1 app replica, Valkey, 4 sends at a time per message (already so in Go).
- Seven runs of each variant with 128 users, compare runs 5-7. Then 256 users, where running out of ports should
  show.
- Measure, without changing the Go code:
  - sockets in TIME_WAIT and connections opened, in the app and gateway pods: from `/proc`, every few seconds;
  - drain time: from the app's debug log, which has a timestamped line for every push;
  - failed sends: from the app's error log and the gateway's push counter, by outcome;
  - CPU, garbage collection and goroutines: from Go's runtime metrics.
- The time per push in the app (waiting, lookup, HTTP) is not available in Go. Add it only if one variant is clearly
  faster and the reason is unclear.
- The delivery duration works for comparing the Go variants with each other, not with Java: see the notes in
  [section 2 of the results](e2e-p99-vs-go-measurements.md#2-what-the-go-repo-measured).
- For the comparison with Java at 256 users, Java needs a round of its own.
- Known differences that stay: memory limits (Go: 1 GiB gateway, 500 MB app; Java: 2 GiB each).

How to read it:
- TIME_WAIT piles up in A but not in B: the pool was the cause, and HTTP/2 is not needed for it.
- It piles up in both: the cause is elsewhere, and HTTP/2 does solve something a larger pool doesn't.
- HTTP/2 clearly faster than B: worth trying h2c in Java too, on the app-to-gateway hop (undoing that part of
  `ef06c6e`).

## Step 6: is it the garbage collector?
Done for G1, 2026-12-20 ([results and reasoning](e2e-p99-vs-go-measurements.md#13-g1-instead-of-serialgc-20-39-faster-and-closer-to-go)).
- **SerialGC is the "before"** (section 12 of the results): pauses in the app and the gateway added up to 44% of the
  drain time at 128 users and 53% at 256.
- **G1 is the JVM's default for our pods**, and now the baseline for the comparison with Go. It made Java 20% faster at
  128 users and 39% at 256. Java was then still 6% and 20% slower than Go.
- **G1 stays the choice for production**, even if another collector drains faster: a gateway should respond evenly.
- Optional: ParallelGC (`-XX:+UseParallelGC -Xmx1g`), seven runs at 128 users, then four at 256. It shows how much
  throughput G1 costs us for its short pauses.
- The k8s files set G1 since `254b6c3`.
- Possible next steps: repeat the rounds with 1 and 16 sends at a time with G1. Where the garbage came from
  has been found out: mostly from [logging](gateway-debug-logging-cost.md).

## Keep constant, or test separately
- DEBUG JSON logging ([its own draft](gateway-debug-logging-cost.md)), the 1 GB heap with SerialGC (126 MB up to step 3), and 1 app replica against Go's 3.

## Decided
- The default limit is 4 concurrent sends per message, matching Go, so that the runs are comparable.
- The gateway's handler duration and pushes-in-progress metrics stay for good; the `/proc/net` ones are e2e-only.
