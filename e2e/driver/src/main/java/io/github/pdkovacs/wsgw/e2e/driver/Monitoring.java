package io.github.pdkovacs.wsgw.e2e.driver;

import io.github.pdkovacs.wsgw.e2e.driver.service.DeliverySummary;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Duration;
import java.time.Instant;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The driver's meters. Every callback takes the run id last; it goes on the meter as the
 * {@value #RUN_ID_TAG} tag.
 */
public record Monitoring (
        BiConsumer<Integer, String> incMsgRecipientToReachCounter,
        Consumer<String> incMsgCreatedCounter,
        Consumer<String> incMsgParseErrCounter,
        Consumer<String> incOutstandingMsgNotFoundCount,
        Consumer<String> incMsgTextMismatchCounter,
        BiConsumer<Duration, String> recordDeliveryDurationMs,
        BiConsumer<Duration, String> recordDeliveryDurationUs,
        BiConsumer<DeliverySummary, String> recordDeliverySummary
) {
    private static final String RUN_ID_TAG = "runId";

    /**
     * Same as the Go client's unit for all of its meters. An annotation in braces adds no unit suffix
     * to the Prometheus names, so the dashboards' metric names stay as they were.
     */
    private static final String UNIT = "{call}";

    /**
     * Records nothing.
     */
    public static Monitoring noop() {
        return new Monitoring((count, runId) -> {}, runId -> {}, runId -> {}, runId -> {}, runId -> {},
                (duration, runId) -> {}, (duration, runId) -> {}, (summary, runId) -> {});
    }

    /**
     * Meter names and descriptions are the Go client's.
     */
    public static Monitoring micrometer(MeterRegistry registry) {
        var recipientToReach = counter(registry, "ws.e2e.test.client.msg.recipient.counter", "MsgRecipientToReachCounter");
        var created = counter(registry, "ws.e2e.test.client.msg.created", "MsgCreatedCounter");
        var parseErr = counter(registry, "ws.e2e.test.client.msg.parse.error", "MsgParseErrCounter");
        var notFound = counter(registry, "ws.e2e.test.client.outstanding.msg.notfound.error", "MsgNotFoundCounter");
        var textMismatch = counter(registry, "ws.e2e.test.client.outstanding.msg.text.mismatch.error", "dMsgTextMismatchCounter");

        // The Go client's bucket boundaries, less its 0: Micrometer accepts only positive ones
        var deliveryMs = DistributionSummary.builder("ws.e2e.test.delivery.duration.ms")
                .description("Message delivery duration in milliseconds")
                .baseUnit(UNIT)
                .serviceLevelObjectives(1, 2, 5, 10, 25, 50, 100, 250, 500, 1000, 2000, 4000, 8000, 16000)
                .withRegistry(registry);
        var deliveryUs = DistributionSummary.builder("ws.e2e.test.delivery.duration.us")
                .description("Message delivery duration in microseconds")
                .baseUnit(UNIT)
                .withRegistry(registry);

        return new Monitoring(
                (count, runId) -> recipientToReach.withTag(RUN_ID_TAG, runId).increment(count),
                runId -> created.withTag(RUN_ID_TAG, runId).increment(),
                runId -> parseErr.withTag(RUN_ID_TAG, runId).increment(),
                runId -> notFound.withTag(RUN_ID_TAG, runId).increment(),
                runId -> textMismatch.withTag(RUN_ID_TAG, runId).increment(),
                (duration, runId) -> deliveryMs.withTag(RUN_ID_TAG, runId).record(duration.toNanos() / 1_000_000.0),
                (duration, runId) -> deliveryUs.withTag(RUN_ID_TAG, runId).record(duration.toNanos() / 1_000.0),
                (summary, runId) -> {
                    // Set once, when the run is over. The names already have the unit that Prometheus would append
                    secondsGauge(registry, "ws.e2e.test.run.first.delivery.timestamp.seconds",
                            "When the run's first message arrived, in Unix time", runId, unixSeconds(summary.first()));
                    secondsGauge(registry, "ws.e2e.test.run.last.delivery.timestamp.seconds",
                            "When the run's last message arrived, in Unix time", runId, unixSeconds(summary.last()));
                    secondsGauge(registry, "ws.e2e.test.run.stalled.seconds",
                            "How long no message arrived between the first and the last one: all gaps of 10 ms or more",
                            runId, summary.stalled().toNanos() / 1e9);
                });
    }

    private static double unixSeconds(Instant instant) {
        return instant.getEpochSecond() + instant.getNano() / 1e9;
    }

    private static void secondsGauge(MeterRegistry registry, String name, String description, String runId, double value) {
        // The supplier form keeps a strong reference: otherwise, the value would be garbage collected
        Gauge.builder(name, () -> value).description(description).baseUnit("s").tag(RUN_ID_TAG, runId).register(registry);
    }

    private static Meter.MeterProvider<Counter> counter(MeterRegistry registry, String name, String description) {
        return Counter.builder(name).description(description).baseUnit(UNIT).withRegistry(registry);
    }
}
