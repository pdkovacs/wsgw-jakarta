package io.github.pdkovacs.wsgw.routehandlers;

import io.github.pdkovacs.wsgw.*;
import io.github.pdkovacs.wsgw.backpressure.ConnectionGone;
import io.github.pdkovacs.wsgw.backpressure.RetryAfter;
import io.github.pdkovacs.wsgw.backpressure.SendLockWaitTimedOut;
import io.github.pdkovacs.wsgw.clientward.MessagePusher;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Meter.MeterProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

public class MessageRequest extends HttpFilter {

    private static final CtxLogger logger = CtxLogger.of(MessageRequest.class);

    // From 50 µs, as a push on a warm JVM takes a fraction of a millisecond, to 10 s, the default send-lock timeout
    private static final Duration[] DURATION_BUCKETS = {
            Duration.ofNanos(50_000), Duration.ofNanos(100_000), Duration.ofNanos(250_000), Duration.ofNanos(500_000),
            Duration.ofMillis(1), Duration.ofNanos(2_500_000), Duration.ofMillis(5),
            Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
            Duration.ofSeconds(1), Duration.ofMillis(2_500), Duration.ofSeconds(5), Duration.ofSeconds(10)};

    private record Meters(DistributionSummary inFlight, MeterProvider<Timer> durations) {
        static Meters create(MeterRegistry registry) {
            // Deliberately untagged by flow/site: those two tags mark the congestion catalog, and
            // these meters cover the handling of a push as a whole, not a place where one is held
            // up (docs/backpressure.md 2.1).

            // A distribution rather than a gauge: a gauge is read once per metrics export, and
            // would miss a burst of pushes that is over between two of those
            DistributionSummary inFlight = DistributionSummary.builder("wsgw.push.inflight")
                    .description("Pushes being handled by the gateway, as seen by each push when it starts")
                    .baseUnit("{call}")
                    .serviceLevelObjectives(1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096)
                    .register(registry);

            MeterProvider<Timer> durations = Timer.builder("wsgw.push.duration")
                    .description("Time the gateway takes to handle a push, by the HTTP status it answers with")
                    .serviceLevelObjectives(DURATION_BUCKETS)
                    .withRegistry(registry);

            return new Meters(inFlight, durations);
        }
    }

    private static final class PushTooLarge extends Exception {
    }

    private final MessagePusher messagePusher;
    private final int maxPushBytes;
    private final AtomicInteger pushesInFlight = new AtomicInteger();
    private final Meters meters;

    public MessageRequest(MessagePusher messagePusher, int maxPushBytes, MeterRegistry meterRegistry) {
        this.messagePusher = messagePusher;
        this.maxPushBytes = maxPushBytes;
        this.meters = Meters.create(meterRegistry);
    }

    @Override
    protected void doFilter(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException {
        long startedAt = System.nanoTime();
        meters.inFlight().record(pushesInFlight.incrementAndGet());
        try {
            handlePush(req, res);
        } finally {
            pushesInFlight.decrementAndGet();
            meters.durations().withTag("status", String.valueOf(res.getStatus()))
                    .record(Duration.ofNanos(System.nanoTime() - startedAt));
        }
    }

    private void handlePush(HttpServletRequest req, HttpServletResponse res) throws IOException {
        if (!req.getServletPath().startsWith(WsgwPaths.MESSAGE_FROM_APP)) {
            logger.error("Wrong path: {}", req.getServletPath());
            res.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return;
        }

        var connectionId = ConnectionIdExtractor.extract(req.getServletPath(), 1);
        var log = logger.with("connId", connectionId);
        try {
            log.debug("Pushing message to client");
            messagePusher.push(connectionId, readMessage(req));
            res.setStatus(HttpServletResponse.SC_NO_CONTENT);
            log.debug("Message pushed to client");
        } catch (PushTooLarge pushTooLarge) {
            log.warn("Refused a push of more than {} bytes", maxPushBytes);
            res.sendError(413 /*Content Too Large*/, "Message too large");
        } catch (ConnectionGone connectionGone) {
            // The registration gate gave up on this connection; not send congestion.
            res.sendError(410 /*Gone*/, "Connection gone");
        } catch (SendLockWaitTimedOut sendLockWaitTimedOut) {
            // Congestion on the gw_to_client hop, answered here on the inbound hop.
            res.sendError(429 /*Too Many Requests*/, "Retry later");
        } catch (RetryAfter retryAfter) {
            res.addHeader("Retry-After", String.valueOf(retryAfter.getAfterSecs()));
            res.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Client overloaded");
        } catch (Exception e) {
            log.warn("Failed to push message to client", e);
            res.sendError(HttpServletResponse.SC_BAD_GATEWAY, "failed to reach application");
        }
    }

    // Not with getReader(): it decodes as ISO-8859-1 when the request names no charset, as is usual for JSON
    private String readMessage(HttpServletRequest req) throws IOException, PushTooLarge {
        long announced = req.getContentLengthLong(); // -1 if the body is sent in chunks
        if (announced > maxPushBytes) {
            throw new PushTooLarge();
        }
        var in = req.getInputStream();
        // Not readAllBytes(): it allocates 16 KB even for a message of a few hundred bytes
        var body = in.readNBytes(announced >= 0 ? (int) announced : maxPushBytes);
        if (in.read() != -1) {
            throw new PushTooLarge();
        }
        var charset = req.getCharacterEncoding();
        return charset == null ? new String(body, StandardCharsets.UTF_8) : new String(body, charset);
    }
}
