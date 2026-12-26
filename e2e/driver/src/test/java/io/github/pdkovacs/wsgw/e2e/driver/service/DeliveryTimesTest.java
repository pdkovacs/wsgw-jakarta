package io.github.pdkovacs.wsgw.e2e.driver.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class DeliveryTimesTest {

    private static final Instant START = Instant.now();

    private final DeliveryTimes times = new DeliveryTimes();

    @Test
    void nothingDelivered() {
        assertThat(times.summarize()).isEmpty();
    }

    @Test
    void oneDelivery() {
        times.add(at(5));

        assertThat(times.summarize()).contains(new DeliverySummary(at(5), at(5), Duration.ZERO));
    }

    @Test
    void outOfOrderWithGapsBelowAtAndAboveTheThreshold() {
        for (int ms : new int[]{50, 0, 9, 19}) { // gaps: 9, 10 and 31 ms
            times.add(at(ms));
        }

        assertThat(times.summarize()).contains(new DeliverySummary(at(0), at(50), Duration.ofMillis(41)));
    }

    private static Instant at(int ms) {
        return START.plusMillis(ms);
    }
}
