package io.github.pdkovacs.wsgw.e2e.driver.service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Collects when a run's messages arrived at the clients. Metrics are exported only every few seconds, which is
 * longer than most runs take, so the driver has to work out itself how long the deliveries took.
 */
class DeliveryTimes {

    /**
     * Two deliveries at least this far apart count as the run standing still in between.
     */
    private static final Duration STALL_THRESHOLD = Duration.ofMillis(10);

    private final List<Instant> times = new ArrayList<>();

    synchronized void add(Instant receivedAt) {
        times.add(receivedAt);
    }

    /**
     * Empty if nothing has been delivered.
     */
    synchronized Optional<DeliverySummary> summarize() {
        if (times.isEmpty()) {
            return Optional.empty();
        }

        // The receivers run concurrently, so they don't add their times in order
        Collections.sort(times);
        var stalled = Duration.ZERO;
        for (int i = 1; i < times.size(); i++) {
            var gap = Duration.between(times.get(i - 1), times.get(i));
            if (gap.compareTo(STALL_THRESHOLD) >= 0) {
                stalled = stalled.plus(gap);
            }
        }
        return Optional.of(new DeliverySummary(times.getFirst(), times.getLast(), stalled));
    }
}
