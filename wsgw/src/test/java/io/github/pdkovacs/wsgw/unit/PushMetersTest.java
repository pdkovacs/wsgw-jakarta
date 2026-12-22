package io.github.pdkovacs.wsgw.unit;

import io.github.pdkovacs.wsgw.WsgwPaths;
import io.github.pdkovacs.wsgw.backpressure.SendLockWaitTimedOut;
import io.github.pdkovacs.wsgw.clientward.MessagePusher;
import io.github.pdkovacs.wsgw.routehandlers.MessageRequest;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The meters of the gateway's push handling as a whole (docs/backpressure.md §2.1).
 */
@Timeout(10)
public class PushMetersTest {

    private static final long HOLD_MILLIS = 50;
    private static final int MAX_PUSH_BYTES = 1024;

    private final MeterRegistry registry = new SimpleMeterRegistry();

    @Test
    @DisplayName("each push is timed in full and records the pushes in flight when it starts")
    void concurrentPushesAreCountedAndTimed() throws Exception {
        int pushes = 3;
        var allStarted = new CountDownLatch(pushes);
        var underTest = new MessageRequest((_, _) -> {
            allStarted.countDown();
            allStarted.await();
            Thread.sleep(HOLD_MILLIS);
        }, MAX_PUSH_BYTES, registry);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = IntStream.range(0, pushes)
                    .mapToObj(_ -> executor.submit(() -> {
                        push(underTest);
                        return null;
                    }))
                    .toList();
            for (var result : results) {
                result.get();
            }
        }

        // 1, 2 and 3 in flight, in whichever order the pushes started
        assertThat(inFlight().count()).isEqualTo(pushes);
        assertThat(inFlight().totalAmount()).isEqualTo(1 + 2 + 3);
        assertThat(inFlight().max()).isEqualTo(3);
        assertThat(duration("204").count()).isEqualTo(pushes);
        assertThat(duration("204").totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(pushes * HOLD_MILLIS);
    }

    @Test
    @DisplayName("a refused push is timed under the status it is answered with and leaves the in-flight count")
    void refusedPushIsTimedUnderItsStatus() throws Exception {
        MessagePusher refusing = (connectionId, _) -> {
            throw new SendLockWaitTimedOut(connectionId);
        };
        var underTest = new MessageRequest(refusing, MAX_PUSH_BYTES, registry);

        push(underTest);
        push(underTest);

        assertThat(duration("429").count()).isEqualTo(2);
        assertThat(inFlight().max()).isEqualTo(1);
    }

    // -----------------------------------------------------------------------------
    // --- helpers ---
    // -----------------------------------------------------------------------------

    private DistributionSummary inFlight() {
        return registry.get("wsgw.push.inflight").summary();
    }

    private Timer duration(String status) {
        return registry.get("wsgw.push.duration").tag("status", status).timer();
    }

    private static void push(MessageRequest underTest) throws Exception {
        var request = mock(HttpServletRequest.class);
        when(request.getServletPath()).thenReturn(WsgwPaths.MESSAGE_FROM_APP + "/connection-1");
        var body = mock(ServletInputStream.class);
        when(body.readNBytes(anyInt())).thenReturn("a message".getBytes(UTF_8));
        when(body.read()).thenReturn(-1);
        when(request.getInputStream()).thenReturn(body);

        var status = new AtomicInteger(HttpServletResponse.SC_OK);
        var response = mock(HttpServletResponse.class);
        when(response.getStatus()).thenAnswer(_ -> status.get());
        doAnswer(invocation -> {
            status.set(invocation.getArgument(0));
            return null;
        }).when(response).sendError(anyInt(), anyString());
        doAnswer(invocation -> {
            status.set(invocation.getArgument(0));
            return null;
        }).when(response).setStatus(anyInt());

        underTest.doFilter(request, response, mock(FilterChain.class));
    }
}
