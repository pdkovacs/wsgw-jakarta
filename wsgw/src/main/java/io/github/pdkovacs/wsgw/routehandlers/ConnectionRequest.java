package io.github.pdkovacs.wsgw.routehandlers;

import io.github.pdkovacs.wsgw.AppPaths;
import io.github.pdkovacs.wsgw.CircuitBreaker;
import io.github.pdkovacs.wsgw.socket.ConnectionIdProvider;
import io.github.pdkovacs.wsgw.WsgwPaths;
import io.github.pdkovacs.wsgw.appward.Request;
import io.github.pdkovacs.wsgw.appward.TimeoutPhase;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class ConnectionRequest extends HttpFilter {

    public static final double MIN_ADMISSION_HOLD_DOWN_JITTER_FRACTION = 0.5;

    /**
     * The connect-latency quantile the admission 503's {@code Retry-After} is derived from.
     * The estimating timer must be built to track it ({@code publishPercentiles}) for it to be
     * readable back, so the two uses are bound to this one constant.
     */
    private static final double ADMISSION_QUANTILE = 0.9;

    private static final CtxLogger logger = CtxLogger.of(ConnectionRequest.class);

    private record Meters(Map<TimeoutPhase, Counter> connectTimeouts, AtomicInteger inFlightConnects,
                          Timer connectLatency, Timer connectLatencyEstimate) {
        static Meters create(MeterRegistry registry) {
            // Both meters observe the CONNECT flow's outbound hop (gw_to_app): how long the
            // app takes to acknowledge, and how many acknowledgements are outstanding. The
            // signals they drive are emitted on the inbound hop, below in doFilter.

            // -- timeouts, by the phase of the exchange the wait budget ran out in
            var connectTimeouts = new EnumMap<TimeoutPhase, Counter>(TimeoutPhase.class);
            for (var phase : TimeoutPhase.values()) {
                connectTimeouts.put(phase, Counter.builder("wsgw.connect.timeouts")
                        .tag("flow", "connect")
                        .tag("site", "gw_to_app")
                        .tag(TimeoutPhase.TAG, phase.tagValue())
                        .register(registry));
            }

            // -- in-flights
            AtomicInteger inFlightConnects = new AtomicInteger(0);
            Gauge.builder("wsgw.connect.inflight", inFlightConnects, AtomicInteger::get)
                    .tag("flow", "connect")
                    .tag("site", "gw_to_app")
                    .register(registry);

            Timer connectLatency = Timer.builder("wsgw.connect.latency")
                    .tag("flow", "connect")
                    .tag("site", "gw_to_app")
                    .register(registry);

            // The same samples again, for the admission Retry-After to read the quantile back
            // from. Not every registry keeps it readable (OpenTelemetryMeterRegistry, which Main
            // exports through, drops publishPercentiles), so this one is kept apart from the
            // export, in a registry of its own.
            Timer connectLatencyEstimate = Timer.builder("wsgw.connect.latency.estimate")
                    .publishPercentiles(ADMISSION_QUANTILE)
                    .register(new SimpleMeterRegistry());

            return new Meters(connectTimeouts, inFlightConnects, connectLatency, connectLatencyEstimate);
        }

        void recordConnectLatency(Duration latency) {
            connectLatency.record(latency);
            connectLatencyEstimate.record(latency);
        }
    }

    private final Request appwardRequest;
    private final ConnectionIdProvider connectionIdProvider;
    private final int maxInflightConnections;
    private final Duration connectWaitTimeout;
    private final CircuitBreaker circuitBreaker;
    private final Duration defaultAdmissionHoldDown;
    private final Meters meters;

    public ConnectionRequest(
            Request appwardRequest,
            ConnectionIdProvider connectionIdProvider,
            int maxInflightConnections,
            Duration connectWaitTimeout,
            CircuitBreaker circuitBreaker,
            Duration defaultAdmissionHoldDown,
            MeterRegistry meterRegistry) {
        this.appwardRequest = appwardRequest;
        this.connectionIdProvider = connectionIdProvider;
        this.maxInflightConnections = maxInflightConnections;
        this.connectWaitTimeout = connectWaitTimeout;
        this.circuitBreaker = circuitBreaker;
        this.defaultAdmissionHoldDown = defaultAdmissionHoldDown;
        this.meters = Meters.create(meterRegistry);
    }

    @Override
    protected void doFilter(HttpServletRequest req,
                            HttpServletResponse res,
                            FilterChain chain) throws IOException, ServletException {
        String path = req.getServletPath();
        if (!path.startsWith(WsgwPaths.CONNECT_FROM_CLIENT)) {
            res.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return;
        }

        var holdDown = circuitBreaker.jitteredRemaining();
        if (holdDown != null) {
            res.addHeader("Retry-After", String.valueOf(holdDown.getSeconds()));
            res.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Too many connect requests");
            return;
        }

        var reqHeaders = Request.getRequestHeaders(req);

        var connectionId = this.connectionIdProvider.generateId();

        int appStatus;
        long start = System.nanoTime();
        try {
            var inFlights = meters.inFlightConnects.incrementAndGet();
            logger.debug("inFlightConnects: {}, in excess: {}", inFlights, inFlights - maxInflightConnections);
            if (inFlights > maxInflightConnections) {
                res.addHeader("Retry-After", String.valueOf(jitteredAdmissionHoldDown()));
                res.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Too many connect requests in-flight");
                return;
            }
            start = System.nanoTime();
            appStatus = registerWithApp(reqHeaders, connectionId); // blocking; cheap on a virtual thread
            meters.recordConnectLatency(Duration.ofNanos(System.nanoTime() - start));
        } catch (HttpTimeoutException timeoutException) {
            // A connect-phase expiry (HttpConnectTimeoutException, a subclass) is a timeout like
            // any other: it burned the whole wait. The phase tag keeps the two tellable apart.
            meters.connectTimeouts().get(TimeoutPhase.of(timeoutException)).increment();
            meters.recordConnectLatency(Duration.ofNanos(System.nanoTime() - start));
            circuitBreaker.increment();
            res.sendError(HttpServletResponse.SC_GATEWAY_TIMEOUT, "request timed out");
            return;
        } catch (Exception e) {
            logger.error("failed to reach application", e);
            res.sendError(HttpServletResponse.SC_BAD_GATEWAY, "failed to reach application");
            return;
        } finally {
            meters.inFlightConnects.decrementAndGet();
        }

        // Any 2xx accepts the connection, as in the Go wsgw.
        if (appStatus < 200 || appStatus > 299) {
            if (appStatus == HttpServletResponse.SC_UNAUTHORIZED) {
                res.setHeader("WWW-Authenticate", "Basic realm=\"wsgw\""); // same RFC-7235 dance
                res.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            } else {
                res.sendError(HttpServletResponse.SC_BAD_GATEWAY);
            }
            return; // the client never sees a WebSocket handshake
        }

        // Accepted: hand the id to the endpoint by injecting a header the
        // Configurator can read during the handshake, then let the upgrade proceed.
        chain.doFilter(new ConnIdRequestWrapper(req, connectionId), res);
    }

    // Relays the client's connection request to the backend's /connect endpoint
    // and returns the HTTP status the backend answered with. Any 2xx means accepted.
    // The response body is discarded -- only the status code matters here.
    private int registerWithApp(Map<String, List<String>> reqHeaders, String connectionId) throws Exception {
        var log = logger.with("connId", connectionId).with("appwardRequest", appwardRequest);
        log.debug("About to register with app");
        HttpResponse<Void> response = appwardRequest.send(reqHeaders,
                AppPaths.CONNECT_FROM_WSGW + "/" + connectionId,
                "GET", null, connectWaitTimeout);
        log.debug("Registered with app: status {}", response.statusCode());
        return response.statusCode();
    }

    // The ADMISSION_QUANTILE connect latency in seconds, or 0 when the estimating timer holds no
    // recent samples: the quantile covers a sliding window (Micrometer's default: 2 minutes, in
    // 3 rotating buffers), so it empties again when connects stop. 0 also means the quantile is
    // not among those the timer was built to track. That would be a wiring error, not a runtime
    // condition. Both read as "no evidence", which is what jitteredAdmissionHoldDown falls back
    // to defaultAdmissionHoldDown on.
    private double connectLatencyTailSeconds() {
        for (var valueAtPercentile : meters.connectLatencyEstimate().takeSnapshot().percentileValues()) {
            if (valueAtPercentile.percentile() == ADMISSION_QUANTILE) {
                return valueAtPercentile.value(TimeUnit.SECONDS);
            }
        }
        return 0;
    }

    private long jitteredAdmissionHoldDown() {
        var latencyTail = connectLatencyTailSeconds();
        var exact = latencyTail > 0 ? latencyTail : defaultAdmissionHoldDown.toSeconds();
        double fraction = MIN_ADMISSION_HOLD_DOWN_JITTER_FRACTION + ThreadLocalRandom.current().nextDouble() * (1 - MIN_ADMISSION_HOLD_DOWN_JITTER_FRACTION);
        return Math.max(1, Math.round(exact * fraction));
    }
}
