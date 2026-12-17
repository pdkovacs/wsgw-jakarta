package io.github.pdkovacs.wsgw.integration;

import io.github.pdkovacs.wsgw.Configuration;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stress sibling of {@link MessageIT}, kept in its own class because it plays by
 * different rules than the functional tests:
 *
 * Rate, not fail-fast. At this volume a stray transport reset is physical, not a
 * gateway defect. Rather than aborting on the first one, every task runs to completion,
 * failures are collected, and we assert on the aggregate rate. Delivery correctness is still
 * every push that got an OK response must reach its inbox.
 */
@Tag("slow")
@ExtendWith(MessageStressIT.StressStatsOnFailure.class)
public class MessageStressIT {

    private static final CtxLogger logger = CtxLogger.of(MessageStressIT.class);

    // Fraction of transport-level send attempts allowed to fail (e.g. a connection reset)
    // before the run is considered broken. Set to 0.0 to demand a perfectly clean run.
    private static final double MAX_TRANSPORT_FAILURE_RATE = 0.00; // 0.01 is OKish

    // How long a client may go without receiving an expected message before we call it lost.
    private static final int DELIVERY_QUIESCENCE_SECONDS = 15;

    private static final long GB = 1024L * 1024 * 1024;

    // Cap on concurrently in-flight app->client pushes. Keeps the offered load high without letting
    // ~1,000,000 virtual threads (and their buffers) pile up and thrash the *test* JVM's heap.
    // Scaled down on memory-constrained hosts, where fewer in-flight pushes are needed to trigger
    // the same GC pressure.
    private static final int MAX_IN_FLIGHT_PUSHES = totalPhysicalMemoryBytes() <= 32 * GB ? 10000 : 20000;

    // How long phase 2 takes to reach MAX_IN_FLIGHT_PUSHES (see RampedSemaphore)
    private static final Duration PUSH_RAMP_UP = Duration.ofSeconds(5);

    private static final Duration PUSH_TIMEOUT = Duration.ofSeconds(60);

    private final WsgwTestContext wsgwTestContext = new WsgwTestContext();

    // Load state, kept as fields (rather than test-method locals) so a JUnit @Timeout interrupt
    // still leaves them readable by StressStatsOnFailure below.
    private final Collection<ClientTestCtx> processed = new ConcurrentLinkedQueue<>();
    private final Collection<Throwable> transportFailures = new ConcurrentLinkedQueue<>();
    private final LongAdder attempts = new LongAdder();
    private volatile RampedSemaphore inFlight; // created when phase 2 starts, so the ramp starts with it

    private record ClientTestCtx(
            WebsocketTestClient testClient,
            Collection<String> ackedToApp,      // client->app sends that returned OK
            Collection<String> ackedToClient    // app->client pushes that returned OK
    ) {
    }

    @BeforeEach
    public void setUp(@TempDir Path tempDir) throws Exception {
        wsgwTestContext.setUp(tempDir, new Configuration(), PUSH_TIMEOUT);
    }

    @AfterEach
    public void tearDown() throws Exception {
        wsgwTestContext.tearDown();
    }

    @Test
    @Timeout(300)
    void sendReceiveMessagesFromAppMultipleClientsUnderStress() throws Exception {
        final var tcLogger = logger.with("method", "sendReceiveMessagesFromAppMultipleClientsUnderStress");

        final boolean lowCoreHost = Runtime.getRuntime().availableProcessors() <= 4;
        final int nrClients = lowCoreHost ? 300 : 1000;
        final int nrMessagesToSend = lowCoreHost ? 300 : 1000;

        final String wsgwServerName = wsgwTestContext.getWsgwServerName();
        final WsTestClients testClients = wsgwTestContext.wsTestClients;

        // Phase 1: establish every client connection. All share one HTTP push client (see WsTestClients).
        try (var connectExec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < nrClients; i++) {
                connectExec.submit(() -> {
                    try {
                        var client = testClients.connect(wsgwServerName, wsgwTestContext.fakeAppConfig.getApiKey());
                        processed.add(new ClientTestCtx(client,
                                new ConcurrentLinkedQueue<>(), new ConcurrentLinkedQueue<>()));
                    } catch (Throwable t) {
                        transportFailures.add(t);
                        tcLogger.warn("Connect failure", t);
                    }
                    return null;
                });
            }
        } // awaits all connects

        // Phase 2: drive the message load, but cap concurrent in-flight pushes. Without a cap,
        // 1000 clients x 1000 pushes put ~1,000,000 virtual threads (plus buffers) in flight at
        // once and thrash the test JVM into GC oblivion -- exactly what the original fail-fast
        // quietly prevented by aborting at the first error. The semaphore keeps offered load
        // high but finite, so we measure the gateway rather than an OOM. Its permits are ramped up over
        // PUSH_RAMP_UP rather than all there at once.
        inFlight = new RampedSemaphore(MAX_IN_FLIGHT_PUSHES, PUSH_RAMP_UP);
        try (var ramp = inFlight; var sendExec = Executors.newVirtualThreadPerTaskExecutor()) {
            // client -> app: one sequential stream per client (a single WS session must not be
            // sent to concurrently).
            for (ClientTestCtx ctx : processed) {
                sendExec.submit(() -> {
                    var client = ctx.testClient();
                    var connId = client.connectionId();
                    try {
                        for (int i = 0; i < nrMessagesToSend; i++) {
                            attempts.increment();
                            ctx.ackedToApp().add(sendMessageFromClientToApp(client, connId));
                        }
                    } catch (Throwable t) {
                        transportFailures.add(t); // a broken session abandons this client's stream
                        tcLogger.with("connId", connId).warn("Client->app send failure", t);
                    }
                    return null;
                });
            }
            // app -> client: pushes fired concurrently across all clients, throttled so at most
            // MAX_IN_FLIGHT_PUSHES are outstanding (and alive) at any instant.
            for (ClientTestCtx ctx : processed) {
                var client = ctx.testClient();
                for (int i = 0; i < nrMessagesToSend; i++) {
                    inFlight.acquire();
                    attempts.increment();
                    Thread.ofVirtual().start(() -> {
                        try {
                            ctx.ackedToClient().add(client.postMessageFromApp());
                        } catch (Throwable t) {
                            transportFailures.add(t);
                            tcLogger.with("connId", client.connectionId()).warn("App->client push failure", t);
                        } finally {
                            inFlight.release();
                        }
                    });
                }
            }
            inFlight.awaitAllReleased();
        } // awaits all sends

        // Correctness: every acked message must have been delivered to the far inbox.
        assertAllAckedDelivered(processed);

        // Health: the transport-error rate must stay under the tolerance.
        assertFailureRateWithinTolerance(attempts, transportFailures, tcLogger);
    }

    private void assertAllAckedDelivered(Collection<ClientTestCtx> processed) throws Exception {
        final Collection<String> gaps = new ConcurrentLinkedQueue<>();
        try (var verifyExec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (ClientTestCtx ctx : processed) {
                verifyExec.submit(() -> {
                    var connId = ctx.testClient().connectionId();
                    awaitDelivered("client " + connId, ctx.testClient().messageInbox(), ctx.ackedToClient(), gaps);
                    awaitDelivered("app " + connId, wsgwTestContext.getAppInbox(connId), ctx.ackedToApp(), gaps);
                    return null;
                });
            }
        }
        assertThat(gaps).as("acked-but-undelivered messages").isEmpty();
    }

    // Drains an inbox until every acked message has been seen (extras from at-least-once retries are
    // ignored). Reports a gap if the stream goes quiet before all acked messages arrive.
    private static void awaitDelivered(String who, java.util.concurrent.BlockingQueue<Message> inbox,
                                       Collection<String> acked, Collection<String> gaps) throws InterruptedException {
        Set<String> remaining = new HashSet<>(acked);
        while (!remaining.isEmpty()) {
            Message m = inbox.poll(DELIVERY_QUIESCENCE_SECONDS, SECONDS);
            if (m == null) {
                gaps.add(who + ": " + remaining.size() + " acked message(s) never arrived");
                return;
            }
            if (m instanceof Message.Text(String text)) {
                remaining.remove(text);
            }
        }
    }

    private void assertFailureRateWithinTolerance(LongAdder attempts, Collection<Throwable> failures, CtxLogger log) {
        long total = attempts.sum();
        long failed = failures.size();
        double rate = total == 0 ? 0.0 : (double) failed / total;
        Map<String, Long> byType = failureBreakdown(failures);

        log.info("Stress load done: attempts={}, transport failures={} ({}), breakdown={}",
                total, failed, "%.4f%%".formatted(rate * 100), byType);

        assertThat(rate)
                .as("transport failure rate %d/%d, breakdown %s", failed, total, byType)
                .isLessThanOrEqualTo(MAX_TRANSPORT_FAILURE_RATE);
    }

    private static Map<String, Long> failureBreakdown(Collection<Throwable> failures) {
        return failures.stream().collect(
                Collectors.groupingBy(t -> rootCause(t).getClass().getSimpleName(), Collectors.counting()));
    }

    private static String sendMessageFromClientToApp(WebsocketTestClient client, String connId) throws IOException {
        final String message = "%s from client over %s".formatted(Math.random(), connId);
        client.sendText(message);
        return message;
    }

    private static long totalPhysicalMemoryBytes() {
        var osBean = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        return osBean.getTotalMemorySize();
    }

    private static Throwable rootCause(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c;
    }

    // On a @Timeout interrupt, sendReceiveMessagesFromAppMultipleClientsUnderStress() throws before
    // assertFailureRateWithinTolerance() ever runs, so that summary is otherwise lost. This dumps
    // the same kind of snapshot from whatever load state survived the interrupt.
    static class StressStatsOnFailure implements TestWatcher {
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            var test = (MessageStressIT) context.getRequiredTestInstance();
            long total = test.attempts.sum();
            long failed = test.transportFailures.size();
            double rate = total == 0 ? 0.0 : (double) failed / total;

            logger.warn(
                    "Stress load snapshot at failure ({}): clients connected={}, attempts={}, "
                            + "transport failures={} ({}), breakdown={}, pushes in flight now={}",
                    cause.getClass().getSimpleName(), test.processed.size(), total, failed,
                    "%.4f%%".formatted(rate * 100), failureBreakdown(test.transportFailures),
                    test.inFlight == null ? 0 : test.inFlight.inUse());
        }
    }
}
