package io.github.pdkovacs.wsgw.e2e.app.service;

import com.sun.net.httpserver.HttpServer;
import io.github.pdkovacs.wsgw.WsgwPaths;
import io.github.pdkovacs.wsgw.e2e.app.conntrack.InMemoryConnectionTracker;
import io.github.pdkovacs.wsgw.e2e.common.dto.E2EMessage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class PushMetricsTest {

    private static final String RUN_ID = "run-1";
    private static final int CONCURRENT_SENDS = 4;
    private static final long GATEWAY_DELAY_MILLIS = 50;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final InMemoryConnectionTracker tracker = new InMemoryConnectionTracker();
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ExecutorService gatewayThreads = Executors.newVirtualThreadPerTaskExecutor();
    private volatile CountDownLatch firstSendsArrived = new CountDownLatch(CONCURRENT_SENDS);

    private HttpServer gateway;
    private MessageSender sender;

    @BeforeEach
    void startGateway() throws IOException {
        gateway = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gateway.setExecutor(gatewayThreads);
        // Answers nobody before the first sends are all there, so those overlap for certain
        gateway.createContext(WsgwPaths.MESSAGE_FROM_APP, exchange -> {
            try (exchange) {
                var arrived = firstSendsArrived;
                arrived.countDown();
                arrived.await();
                Thread.sleep(GATEWAY_DELAY_MILLIS);
                exchange.sendResponseHeaders(200, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        gateway.start();

        var address = "localhost:" + gateway.getAddress().getPort();
        sender = new MessageSender(
                tracker,
                new WsgwClient(httpClient, address, WsgwClient.Monitoring.micrometer(registry)),
                CONCURRENT_SENDS,
                MessageSender.Monitoring.micrometer(registry));
    }

    @AfterEach
    void stopAll() {
        sender.close();
        gateway.stop(0);
        gatewayThreads.shutdownNow();
        httpClient.shutdownNow();
    }

    @Test
    void recordsQueueWaitRoundTripAndPushesInFlightByRun() {
        var recipients = connectedUsers(CONCURRENT_SENDS + 1);

        sender.sendAll(List.of(message(RUN_ID, recipients)));

        var inFlight = registry.get("e2eapp.push.inflight").tag("runId", RUN_ID).summary();
        assertThat(inFlight.count()).isEqualTo(recipients.size());
        assertThat(inFlight.max()).isEqualTo(CONCURRENT_SENDS);

        var roundTrip = registry.get("e2eapp.push.round_trip").tags("runId", RUN_ID, "status", "200").timer();
        assertThat(roundTrip.count()).isEqualTo(recipients.size());

        // The last recipient had to wait for one of the first pushes to be answered
        var queueWait = registry.get("e2eapp.push.queue.wait").tag("runId", RUN_ID).timer();
        assertThat(queueWait.count()).isEqualTo(recipients.size());
        assertThat(queueWait.max(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(GATEWAY_DELAY_MILLIS);
    }

    @Test
    void concurrentMessagesDoNotShareTheLimit() throws Exception {
        firstSendsArrived = new CountDownLatch(2 * CONCURRENT_SENDS);
        var recipients = connectedUsers(CONCURRENT_SENDS + 1);

        try (var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = IntStream.range(0, 2)
                    .mapToObj(_ -> requests.submit(() -> sender.sendAll(List.of(message(RUN_ID, recipients)))))
                    .toList();
            for (var result : results) {
                result.get();
            }
        }

        var inFlight = registry.get("e2eapp.push.inflight").tag("runId", RUN_ID).summary();
        assertThat(inFlight.count()).isEqualTo(2 * recipients.size());
        assertThat(inFlight.max()).isEqualTo(2 * CONCURRENT_SENDS);
        assertThat(registry.get("e2eapp.push.round_trip").tags("runId", RUN_ID, "status", "200").timer().count())
                .isEqualTo(2 * recipients.size());
    }

    @Test
    void pushWithoutResponseIsRecordedAsErrorAndIsNoLongerInFlight() {
        var recipients = connectedUsers(1);
        gateway.stop(0);

        sender.sendAll(List.of(message(null, recipients), message(null, recipients)));

        var roundTrip = registry.get("e2eapp.push.round_trip").tags("runId", "unknown", "status", "error").timer();
        assertThat(roundTrip.count()).isEqualTo(2);
        assertThat(registry.get("e2eapp.push.inflight").tag("runId", "unknown").summary().max()).isEqualTo(1);
    }

    // -----------------------------------------------------------------------------
    // --- helpers ---
    // -----------------------------------------------------------------------------

    private List<String> connectedUsers(int count) {
        var users = IntStream.rangeClosed(1, count).mapToObj(i -> "user" + i).toList();
        users.forEach(user -> tracker.addConnection(user, "connection-of-" + user));
        return users;
    }

    private static E2EMessage message(String runId, List<String> recipients) {
        return new E2EMessage(runId, "message-1", "sender", recipients, "text", null, null, null);
    }
}
