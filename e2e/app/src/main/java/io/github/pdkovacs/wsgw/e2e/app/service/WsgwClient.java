package io.github.pdkovacs.wsgw.e2e.app.service;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.util.JsonRecyclerPools;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.pdkovacs.wsgw.WsgwPaths;
import io.github.pdkovacs.wsgw.e2e.common.dto.E2EMessage;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The app's side of the PUSH flow's app-to-gateway hop: one POST per connection.
 */
public class WsgwClient {

    private static final CtxLogger logger = CtxLogger.of(WsgwClient.class);
    // Jackson keeps its buffers per thread by default, which is no use when every push runs on a new virtual
    // thread: it allocated about 19 KB for each message. Its shared pool makes that about 1 KB.
    private static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
            .recyclerPool(JsonRecyclerPools.sharedConcurrentDequePool())
            .build());
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient httpClient;
    private final String baseUrl;
    private final Monitoring monitoring;
    private final AtomicInteger pushesInFlight = new AtomicInteger();

    public interface Monitoring {

        /**
         * Called as each push starts.
         *
         * @param count the pushes now waiting for the gateway's response, this one included
         */
        void recordPushesInFlight(int count, String runId);

        /**
         * @param status the gateway's HTTP status code, or {@code "error"} if no response arrived
         */
        void recordRoundTrip(Duration roundTrip, String status, String runId);

        static Monitoring micrometer(MeterRegistry registry) {
            // A distribution rather than a gauge: a gauge is read once per metrics export, and a
            // run can be over between two of those
            var inFlight = DistributionSummary.builder("e2eapp.push.inflight")
                    .description("Pushes waiting for the gateway's response, as seen by each push when it starts")
                    .baseUnit("{call}")
                    .serviceLevelObjectives(1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096)
                    .withRegistry(registry);
            // Only the HTTP exchange: compare it with the gateway's own handler duration
            var roundTrips = Timer.builder("e2eapp.push.round_trip")
                    .description("Duration of the app-to-gateway HTTP exchange of a push")
                    .serviceLevelObjectives(PushBuckets.DURATIONS)
                    .withRegistry(registry);

            return new Monitoring() {
                @Override
                public void recordPushesInFlight(int count, String runId) {
                    inFlight.withTag("runId", runIdTag(runId)).record(count);
                }

                @Override
                public void recordRoundTrip(Duration roundTrip, String status, String runId) {
                    roundTrips.withTags("runId", runIdTag(runId), "status", status).record(roundTrip);
                }
            };
        }

        private static String runIdTag(String runId) {
            return Objects.requireNonNullElse(runId, "unknown");
        }
    }

    /**
     * @param wsgwServer the gateway's {@code host:port}
     */
    public WsgwClient(HttpClient httpClient, String wsgwServer, Monitoring monitoring) {
        this.httpClient = httpClient;
        this.baseUrl = "http://" + wsgwServer;
        this.monitoring = monitoring;
    }

    /**
     * @return the gateway's HTTP status code
     */
    public int sendToConnection(String connectionId, E2EMessage message) throws IOException, InterruptedException {
        String url = baseUrl + WsgwPaths.MESSAGE_FROM_APP + "/" + connectionId;
        byte[] body = MAPPER.writeValueAsBytes(message);

        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .header("Content-Type", "application/json")
                .timeout(REQUEST_TIMEOUT)
                .build();

        int status = timedSend(request, message.runId());
        logger.with("connectionId", connectionId).debug("POST {} -> {}", url, status);
        return status;
    }

    private int timedSend(HttpRequest request, String runId) throws IOException, InterruptedException {
        monitoring.recordPushesInFlight(pushesInFlight.incrementAndGet(), runId);
        var status = "error";
        long startedAt = System.nanoTime();
        try {
            int statusCode = httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            status = String.valueOf(statusCode);
            return statusCode;
        } finally {
            var roundTrip = Duration.ofNanos(System.nanoTime() - startedAt);
            pushesInFlight.decrementAndGet();
            monitoring.recordRoundTrip(roundTrip, status, runId);
        }
    }
}
