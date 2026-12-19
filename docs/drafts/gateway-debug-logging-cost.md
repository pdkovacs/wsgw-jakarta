# Does DEBUG logging limit the gateway's throughput?

Draft, 2026-12-20. Split off from [the HTTP/1.1 investigation](e2e-http1-vs-http2-plan.md), to keep that one
focused.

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

## How to test it
- Make the gateway's log level an env setting in `wsgw/src/main/resources/logback.xml`, still DEBUG by default:
  `<logger name="io.github.pdkovacs.wsgw" level="${WSGW_LOG_LEVEL:-DEBUG}"/>`. Tried on 2026-12-19: logback reads
  the variable, and falls back to DEBUG without it. Add it to the README's table of environment variables.
- Seven runs at 4 sends per message with the gateway at INFO; compare runs 5-7 with section 8 of the results.
- Leave the app at DEBUG: the drain time is calculated from its log lines.
- If throughput rises clearly, logging is the limit, or a large part of it. If it doesn't, profile the gateway.

## If it is the limit
- Options: fewer lines per push, an asynchronous appender, or INFO by default.
