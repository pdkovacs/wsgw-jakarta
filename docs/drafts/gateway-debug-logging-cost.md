# Does DEBUG logging limit the gateway's throughput?

Draft, 2026-12-20. Split off from [the HTTP/1.1 investigation](e2e-http1-vs-http2-plan.md), to keep that one
focused.

**Answer, 2026-12-20: yes, the way it was written.** With the logs written from a background thread, and all debug lines
kept, Java went from about 15,400 to about 24,000 pushes/s, and is now faster than Go ([results](e2e-p99-vs-go-measurements.md#15-logging-from-a-background-thread-java-is-faster-than-go)).

**What led there:** a Flight Recorder recording shows that logging creates more garbage than anything else, 48% in
the gateway and 33% in the app, and that pushes queue for the console
([results](e2e-p99-vs-go-measurements.md#14-where-javas-garbage-comes-from-mostly-buffers-that-are-used-for-one-push)).
The [plan](#plan-less-garbage) below covers logging and the other causes found.

## Why it is a suspect
- With the cap and the small heap out of the way, throughput levels off at about 13,000-14,000 pushes/s, whether
  128 or 512 pushes are in flight ([results](e2e-p99-vs-go-measurements.md#10-the-sweep-1-4-and-16-sends-at-a-time-per-message)).
  Something that all pushes share seems to be the limit.
- In one 128-user run, the gateway wrote about 50,000 DEBUG lines (15.6 MB) for 11,839 pushes, roughly four per
  push. The app wrote about one per push.
- All lines go through one synchronous `ConsoleAppender`, which writes one at a time.

## Why it may not be
- The Go gateway also runs at debug level and is believed to log about as much per push, yet to be faster. Neither
  has been measured.
- Answered in part: the number of lines matters less than how they are written. The Go version uses zerolog, which is
  built to allocate very little.

## How to test it
Step 2 of the plan below replaces this test: it keeps the debug lines. This one remains useful for finding out
what logging costs altogether.

- Make the gateway's log level an env setting in `wsgw/src/main/resources/logback.xml`, still DEBUG by default:
  `<logger name="io.github.pdkovacs.wsgw" level="${WSGW_LOG_LEVEL:-DEBUG}"/>`. Tried on 2026-12-19: logback reads
  the variable, and falls back to DEBUG without it. Add it to the README's table of environment variables.
- Seven runs at 4 sends per message with the gateway at INFO; compare runs 5-7 with section 8 of the results.
- Leave the app at DEBUG: the drain time is calculated from its log lines.
- If throughput rises clearly, logging is the limit, or a large part of it. If it doesn't, profile the gateway.

## Plan: less garbage

One change at a time, each with the same rounds as in section 13 of the results (G1, seven runs at 128 users, then four
at 256), and each in its own commit. Compare with section 13: 15,352 pushes/s at 128 users, 15,496 at 256.

### 1. Read the message in one go (gateway)
Written, 2026-12-20. It gets no rounds of its own: its effect is expected to be too small to see, so it is measured
together with step 2. This was also a bug fix (`188b45d`). `MessageRequest.handlePush` read
the message with `getReader().lines()`, which changed it:
- **Accented characters were garbled** if the `Content-Type` had no `charset`, as with our own e2e app: Tomcat then
  assumes ISO-8859-1. `árvíz` arrived as `Ã¡rvÃ­z`. The load test didn't notice, because its messages are ASCII only.
- `\r\n` became `\n`, and a line break at the end was lost.

It matters how the body is read. Measured in a small Tomcat, with a message of 400 bytes:

| | Allocated per push |
|---|---|
| `getReader().lines()`, before | 9.5 KB |
| `readAllBytes()`, as in `188b45d` | 17.3 KB: it always starts with a 16 KB buffer |
| `readNBytes()` with the announced length, now | 0.9 KB |

**There is now a size limit**, `WSGW_MAX_PUSH_BYTES`, 256 KB by default. A larger push is answered with 413. Streaming the
message to the client instead would hold the connection's send lock while the body is being read, and a sender that fails
halfway would leave the client with half a message.

### 2. Write the logs from a background thread (gateway and app)
**Done**, 2026-12-20 (`33b079c`), measured together with step 1 ([results](e2e-p99-vs-go-measurements.md#15-logging-from-a-background-thread-java-is-faster-than-go)): 54% faster at 128 users, 57% at 256.

Put an asynchronous appender in front of the console, in both `logback.xml` files. One long-lived thread then encodes
and writes all lines: it can reuse its buffers, and pushes no longer queue for the console. Saves about 22 KB per push
in the gateway and 17 KB in the app.

**No setting of the encoder does the same.** It accepts Jackson's shared pool, but that doesn't help: it seems to give the
buffers back only once the thread is gone and garbage-collected. Measured with a new virtual thread per push:

| Allocated per push | As now | Jackson's shared pool | Background thread |
|---|---|---|---|
| 1 log line | 20.2 KB | 20.0 KB | 1.8 KB |
| 4 log lines | 23.5 KB | 23.6 KB | 6.0 KB |

Logback's own `AsyncAppender` would do, but not with its default settings:
- **`discardingThreshold` must be 0.** By default it drops DEBUG and INFO lines once its queue is 80% full. Lines would be
  missing, and our measurements count the app's DEBUG lines.
- **`queueSize` must be larger** than the default 256, for example 8192.
- **A full queue** makes the pushes wait again, as now (`neverBlock` stays false). No lines are lost.
- **At shutdown** the queue has to be written out, or the last lines are lost: both `Main` classes stop Logback as
  their very last step. In a crash they are lost anyway.

`BackgroundLoggingTest` checks that a burst larger than the queue loses no lines. With the default
`discardingThreshold`, 72% of them were lost.

**Synchronous logging stays possible**, for audit logging for example: a logger attached to the `JSON` appender
directly has written its line when the call returns. `logback.xml` shows how. Each such line costs the full set of
buffers again, so it isn't meant for every push.

Measured with 1,024 virtual threads at a time, 4 lines each, and nothing else running:

| | Before | Background thread |
|---|---|---|
| Lines per second | 273,000 | 564,000 |
| Allocated per push | 25.7 KB | 6.7 KB |

The encoder library's own background appender was no option: it relies on `sun.misc.Unsafe` methods that are about to be
removed from the JDK, and in a quick trial its lines never arrived (not looked into).

### 3. Keep more connection handlers in Tomcat (gateway)
**Done**, 2026-12-20 (`8c909b1`), measured together with step 4 ([results](e2e-p99-vs-go-measurements.md#16-handlers-and-buffers-for-virtual-threads-and-logging-in-go)): nothing got slower. It is needed
because of virtual threads: Tomcat's default of 200 matches its platform threads.

Set `processorCache` on the connector in `Wsgw.java`, next to `acceptCount`. `-1` keeps them all, in line with
`maxConnections`. The price is memory: they are kept after a peak. Saves about 15 KB per push, if this is the cause.

### 4. Share Jackson's buffers between threads (app)
**Done**, 2026-12-20 (`4a5010a`), measured together with step 3. Also needed because of virtual threads.

Build the mapper in `WsgwClient` with `JsonRecyclerPools.sharedConcurrentDequePool()`, Jackson's pool for virtual
threads, which is off by default in our versions. Measured for one message of 300 characters: 1.2 KB instead of 19.6 KB.
Saves about 13 KB per push, in the test app only. The gateway doesn't use Jackson for messages.

### Afterwards
All four steps are done. From here on, compare with section 16 of the results: 23,601 pushes/s at 128 users, 25,420 at
256. Another recording with Flight Recorder would show how much garbage is left. Whether logging slows Go down too:
probably only a little ([benchmark](e2e-p99-vs-go-measurements.md#16-handlers-and-buffers-for-virtual-threads-and-logging-in-go)).
