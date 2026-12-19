package io.github.pdkovacs.wsgw.e2e.app.service;

import io.github.pdkovacs.wsgw.e2e.app.conntrack.WsConnections;
import io.github.pdkovacs.wsgw.e2e.common.dto.E2EMessage;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Delivers messages to every connection of every recipient. Messages go out one after
 * the other; within a message, recipients are served concurrently, at most
 * {@value #MAX_CONCURRENT_RECIPIENT_SENDS} at a time.
 *
 * <p>Owns the fan-out executor: whoever creates it closes it.
 */
public class MessageSender implements AutoCloseable {

    private static final CtxLogger logger = CtxLogger.of(MessageSender.class);
    private static final int MAX_CONCURRENT_RECIPIENT_SENDS = 4;

    private final WsConnections wsConnections;
    private final WsgwClient wsgwClient;
    // Shared by all messages being sent. newFixedThreadPool puts an unbounded queue in front
    // of its threads: when all are busy, further sends wait there, however many there are.
    private final ExecutorService fanOutExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_RECIPIENT_SENDS);

    public interface Monitoring {
        void incStaleWsConnIdCounter(String runId);

        /**
         * @param wait how long a recipient's send was held up by the limit on concurrent sends
         */
        void recordQueueWait(Duration wait, String runId);

        /**
         * The stale connection-id counter's name and description are the Go app's; the unit and
         * the run-id tag are as in
         * {@link io.github.pdkovacs.wsgw.e2e.app.routehandlers.Monitoring}.
         */
        static Monitoring micrometer(MeterRegistry registry) {
            var staleConnectionIds = Counter.builder("stale.wsconnid.counter")
                    .description("Number of stale WebSocket connection-ids encountered")
                    .baseUnit("{call}")
                    .withRegistry(registry);
            var queueWaits = Timer.builder("e2eapp.push.queue.wait")
                    .description("Time a recipient's send waits for its turn in the app")
                    .serviceLevelObjectives(PushBuckets.DURATIONS)
                    .withRegistry(registry);

            return new Monitoring() {
                @Override
                public void incStaleWsConnIdCounter(String runId) {
                    staleConnectionIds.withTag("runId", runIdTag(runId)).increment();
                }

                @Override
                public void recordQueueWait(Duration wait, String runId) {
                    queueWaits.withTag("runId", runIdTag(runId)).record(wait);
                }
            };
        }

        private static String runIdTag(String runId) {
            return Objects.requireNonNullElse(runId, "unknown");
        }
    }
    private final Monitoring monitoring;

    public MessageSender(WsConnections wsConnections, WsgwClient wsgwClient, Monitoring monitoring) {
        this.wsConnections = wsConnections;
        this.wsgwClient = wsgwClient;
        this.monitoring = monitoring;
    }

    public void sendAll(List<E2EMessage> messages) {
        logger.debug("sending messages count={}", messages.size());
        for (E2EMessage message : messages) {
            sendToRecipients(message);
        }
    }

    @Override
    public void close() {
        fanOutExecutor.close();
    }

    private void sendToRecipients(E2EMessage message) {
        List<String> recipients = message.recipients() == null ? List.of() : message.recipients();
        long queuedAt = System.nanoTime();
        List<CompletableFuture<Void>> tasks = recipients.stream()
                .map(userId -> CompletableFuture.runAsync(() -> {
                    monitoring.recordQueueWait(Duration.ofNanos(System.nanoTime() - queuedAt), message.runId());
                    sendToUserDevices(userId, message);
                }, fanOutExecutor))
                .toList();
        CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])).join();
    }

    private void sendToUserDevices(String userId, E2EMessage message) {
        var mLogger = logger.with("userId", userId);
        try {
            var connIds = wsConnections.getConnections(userId);
            for (String connectionId : connIds) {
                var cLogger = mLogger.with("connectionId", connectionId);
                try {
                    int status = wsgwClient.sendToConnection(connectionId, message);
                    // The gateway no longer knows the connection: stop tracking it
                    if (status == HttpURLConnection.HTTP_NOT_FOUND || status == HttpURLConnection.HTTP_GONE) {
                        monitoring.incStaleWsConnIdCounter(message.runId());
                        wsConnections.removeConnection(userId, connectionId);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    cLogger.warn("interrupted while pushing message");
                    return;
                } catch (IOException | RuntimeException e) {
                    cLogger.error("failed to push message", e);
                }
            }
        } catch (Exception e) {
            mLogger.error("failed to push message", e);
        }
    }
}
