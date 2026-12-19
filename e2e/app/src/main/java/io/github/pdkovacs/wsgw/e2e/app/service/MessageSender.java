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
import java.util.concurrent.Semaphore;

/**
 * Delivers messages to every connection of every recipient. The messages of one
 * {@link #sendAll} go out one after the other; within a message, recipients are served
 * concurrently, up to a limit. The limit is per message: concurrent {@code sendAll} calls
 * don't share it, so the app as a whole has no limit of its own.
 *
 * <p>Owns the fan-out executor: whoever creates it closes it.
 */
public class MessageSender implements AutoCloseable {

    private static final CtxLogger logger = CtxLogger.of(MessageSender.class);

    private final WsConnections wsConnections;
    private final WsgwClient wsgwClient;
    private final int maxConcurrentSendsPerMessage;
    // Shared by all messages being sent, and starts every send at once on a virtual thread of its
    // own: what makes sends wait is their message's semaphore, see sendOnceSlotIsFree
    private final ExecutorService fanOutExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public interface Monitoring {
        void incStaleWsConnIdCounter(String runId);

        /**
         * @param wait how long a recipient's send was held up by its message's limit on concurrent sends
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

    /**
     * @param maxConcurrentSendsPerMessage how many of a message's recipients are served at a time
     */
    public MessageSender(
            WsConnections wsConnections,
            WsgwClient wsgwClient,
            int maxConcurrentSendsPerMessage,
            Monitoring monitoring) {
        this.wsConnections = wsConnections;
        this.wsgwClient = wsgwClient;
        this.maxConcurrentSendsPerMessage = maxConcurrentSendsPerMessage;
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
        var sendSlots = new Semaphore(maxConcurrentSendsPerMessage);
        long queuedAt = System.nanoTime();
        List<CompletableFuture<Void>> tasks = recipients.stream()
                .map(userId -> CompletableFuture.runAsync(
                        () -> sendOnceSlotIsFree(userId, message, sendSlots, queuedAt), fanOutExecutor))
                .toList();
        CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])).join();
    }

    private void sendOnceSlotIsFree(String userId, E2EMessage message, Semaphore sendSlots, long queuedAt) {
        try {
            sendSlots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.with("userId", userId).warn("interrupted while waiting to push message");
            return;
        }
        try {
            monitoring.recordQueueWait(Duration.ofNanos(System.nanoTime() - queuedAt), message.runId());
            sendToUserDevices(userId, message);
        } finally {
            sendSlots.release();
        }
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
