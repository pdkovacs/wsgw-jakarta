package io.github.pdkovacs.wsgw.e2e.app.conntrack;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

/**
 * Times every call to a tracker, whatever its backend, so that backends can be compared.
 * The time is what the caller sees: it includes any wait for the client's connection and
 * the client's own retries.
 *
 * <p>Owns the tracker it wraps: closing this closes that.
 */
public class TimedWsConnections implements WsConnections {

    private static final String METER_NAME = "e2eapp.conntrack.duration";
    // Histogram bucket boundaries, 100 µs to 2.5 s
    private static final Duration[] BUCKETS = {
            Duration.ofNanos(100_000), Duration.ofNanos(250_000), Duration.ofNanos(500_000),
            Duration.ofMillis(1), Duration.ofNanos(2_500_000), Duration.ofMillis(5),
            Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
            Duration.ofSeconds(1), Duration.ofMillis(2_500)};

    private final WsConnections delegate;
    private final MeterRegistry registry;
    private final String backend;

    /**
     * @param backend the meter's {@code backend} tag
     */
    public TimedWsConnections(WsConnections delegate, String backend, MeterRegistry registry) {
        this.delegate = delegate;
        this.backend = backend;
        this.registry = registry;
    }

    @Override
    public void addConnection(String userId, String connId) {
        timed("add", () -> {
            delegate.addConnection(userId, connId);
            return null;
        });
    }

    @Override
    public boolean removeConnection(String userId, String connId) {
        return timed("remove", () -> delegate.removeConnection(userId, connId));
    }

    @Override
    public List<String> getConnections(String userId) {
        return timed("get", () -> delegate.getConnections(userId));
    }

    @Override
    public void close() {
        delegate.close();
    }

    private <T> T timed(String operation, Supplier<T> call) {
        var sample = Timer.start(registry);
        var outcome = "error";
        try {
            T result = call.get();
            outcome = "success";
            return result;
        } finally {
            sample.stop(timer(operation, outcome));
        }
    }

    // register() returns the existing timer after the first call with the same tags
    private Timer timer(String operation, String outcome) {
        return Timer.builder(METER_NAME)
                .description("Duration of connection-tracker calls")
                .tag("backend", backend)
                .tag("operation", operation)
                .tag("outcome", outcome)
                .serviceLevelObjectives(BUCKETS)
                .register(registry);
    }
}
