package io.github.pdkovacs.wsgw.unit;

import io.github.pdkovacs.wsgw.WsgwPaths;
import io.github.pdkovacs.wsgw.routehandlers.MessageRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class PushSizeLimitTest {

    private static final int MAX_PUSH_BYTES = 10;

    private final List<String> pushed = new ArrayList<>();
    private final HttpServletResponse response = mock(HttpServletResponse.class);

    @ParameterizedTest(name = "length announced: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a push as large as the limit is delivered whole")
    void atTheLimit(boolean lengthAnnounced) throws Exception {
        push("0123456789", lengthAnnounced);

        assertThat(pushed).containsExactly("0123456789");
        verify(response, never()).sendError(anyInt(), anyString());
    }

    @ParameterizedTest(name = "length announced: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a push one byte above the limit is refused, not cut off")
    void aboveTheLimit(boolean lengthAnnounced) throws Exception {
        push("0123456789a", lengthAnnounced);

        assertThat(pushed).isEmpty();
        verify(response).sendError(eq(413), anyString());
    }

    private void push(String message, boolean lengthAnnounced) throws Exception {
        var body = message.getBytes(UTF_8);
        var request = mock(HttpServletRequest.class);
        when(request.getServletPath()).thenReturn(WsgwPaths.MESSAGE_FROM_APP + "/connection-1");
        when(request.getContentLengthLong()).thenReturn(lengthAnnounced ? body.length : -1L);
        when(request.getInputStream()).thenReturn(new BodyStream(body));

        new MessageRequest((_, text) -> pushed.add(text), MAX_PUSH_BYTES, new SimpleMeterRegistry())
                .doFilter(request, response, mock(FilterChain.class));
    }

    private static class BodyStream extends ServletInputStream {
        private final ByteArrayInputStream bytes;

        BodyStream(byte[] bytes) {
            this.bytes = new ByteArrayInputStream(bytes);
        }

        @Override
        public int read() {
            return bytes.read();
        }

        @Override
        public boolean isFinished() {
            return bytes.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
            throw new UnsupportedOperationException();
        }
    }
}
