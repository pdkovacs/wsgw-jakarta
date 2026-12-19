package io.github.pdkovacs.wsgw.e2e.app.service;

import java.time.Duration;

/**
 * Histogram bucket boundaries shared by the push timers, so that their percentiles compare.
 */
final class PushBuckets {

    // 100 µs (a push on a warm JVM takes a fraction of a millisecond) to 10 s
    static final Duration[] DURATIONS = {
            Duration.ofNanos(100_000), Duration.ofNanos(250_000), Duration.ofNanos(500_000),
            Duration.ofMillis(1), Duration.ofNanos(2_500_000), Duration.ofMillis(5),
            Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500),
            Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3),
            Duration.ofSeconds(4), Duration.ofSeconds(5), Duration.ofMillis(7_500),
            Duration.ofSeconds(10)};

    private PushBuckets() {
    }
}
