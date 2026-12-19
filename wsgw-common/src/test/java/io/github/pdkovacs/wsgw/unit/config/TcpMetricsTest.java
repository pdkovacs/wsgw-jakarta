package io.github.pdkovacs.wsgw.unit.config;

import io.github.pdkovacs.wsgw.config.TcpMetrics;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TcpMetricsTest {

    @TempDir
    Path procNet;

    @Test
    void reportsWhatTheKernelCounted() throws Exception {
        // As read in an e2e pod, with the tw value changed
        Files.writeString(procNet.resolve("snmp"), """
                Icmp: InMsgs InErrors
                Icmp: 0 0
                Tcp: RtoAlgorithm RtoMin RtoMax MaxConn ActiveOpens PassiveOpens AttemptFails EstabResets CurrEstab
                Tcp: 1 200 120000 -1 205 248 0 0 1
                Udp: InDatagrams NoPorts
                Udp: 12 0
                """);
        Files.writeString(procNet.resolve("sockstat"), """
                sockets: used 5
                TCP: inuse 0 orphan 0 tw 17 alloc 295 mem 1142
                UDP: inuse 0 mem 1068
                """);
        var exporter = new CapturingExporter();

        try (var meterProvider = SdkMeterProvider.builder()
                .registerMetricReader(PeriodicMetricReader.create(exporter)).build()) {
            TcpMetrics.register(meterProvider.get("test"), procNet);
            meterProvider.forceFlush();
        }

        assertThat(exporter.values).isEqualTo(Map.of(
                "tcp.connections.opened{direction=\"outbound\"}", 205L,
                "tcp.connections.opened{direction=\"inbound\"}", 248L,
                "tcp.sockets.time_wait{}", 17L));
    }

    @Test
    void failsAtOnceWhereTheKernelDoesNotProvideThem() {
        var meter = OpenTelemetry.noop().getMeter("test");

        assertThatThrownBy(() -> TcpMetrics.register(meter, procNet.resolve("missing")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing");
    }

    // -----------------------------------------------------------------------------
    // --- helpers ---
    // -----------------------------------------------------------------------------

    private static class CapturingExporter implements MetricExporter {
        final Map<String, Long> values = new ConcurrentHashMap<>();

        @Override
        public CompletableResultCode export(Collection<MetricData> metrics) {
            for (var metric : metrics) {
                metric.getData().getPoints().forEach(point -> values.put(
                        metric.getName() + point.getAttributes(),
                        ((LongPointData) point).getValue()));
            }
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return AggregationTemporality.CUMULATIVE;
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
