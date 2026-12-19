package io.github.pdkovacs.wsgw.config;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.Meter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Diagnostic metrics on the TCP connections under the HTTP connections, to tell whether those are
 * reused: the JDK's {@code HttpClient} has no metrics of its own connection pool.
 *
 * <ul>
 *   <li>{@code tcp.connections.opened}: TCP connections opened so far, by {@code direction}:
 *       {@code outbound} (attempted by this side) or {@code inbound} (accepted);</li>
 *   <li>{@code tcp.sockets.time_wait}: sockets now in TIME_WAIT.</li>
 * </ul>
 *
 * The kernel keeps these numbers per network namespace, not per process: in Kubernetes they are the
 * pod's, but outside a container they are the whole machine's. They include every TCP connection,
 * the metrics export's own among them.
 */
public final class TcpMetrics {

    public static final Path PROC_NET = Path.of("/proc/net");

    private static final AttributeKey<String> DIRECTION = AttributeKey.stringKey("direction");
    private static final Attributes OUTBOUND = Attributes.of(DIRECTION, "outbound");
    private static final Attributes INBOUND = Attributes.of(DIRECTION, "inbound");

    private TcpMetrics() {
    }

    /**
     * @param procNet {@link #PROC_NET}, except in tests
     * @throws IllegalStateException if the numbers can't be read, e.g. because this isn't Linux
     */
    public static void register(Meter meter, Path procNet) {
        // Now rather than at the first export, where a failure would only show up in the log
        try {
            connectionsOpened(procNet);
            timeWaitSockets(procNet);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Cannot read the TCP metrics from " + procNet, e);
        }

        meter.counterBuilder("tcp.connections.opened")
                .setDescription("TCP connections opened in this network namespace")
                .setUnit("{connection}")
                .buildWithCallback(measurement -> {
                    var opened = connectionsOpened(procNet);
                    measurement.record(opened.outbound(), OUTBOUND);
                    measurement.record(opened.inbound(), INBOUND);
                });
        meter.gaugeBuilder("tcp.sockets.time_wait")
                .ofLongs()
                .setDescription("Sockets in TIME_WAIT in this network namespace")
                .setUnit("{socket}")
                .buildWithCallback(measurement -> measurement.record(timeWaitSockets(procNet)));
    }

    private record ConnectionsOpened(long outbound, long inbound) {
    }

    // snmp has two "Tcp:" lines: the column names, then the values. Covers IPv6 too
    private static ConnectionsOpened connectionsOpened(Path procNet) {
        var lines = linesOf(procNet.resolve("snmp"), "Tcp:");
        if (lines.size() != 2) {
            throw new IllegalStateException("Expected two Tcp: lines in snmp, got " + lines.size());
        }
        var names = lines.get(0);
        var values = lines.get(1);
        return new ConnectionsOpened(
                Long.parseLong(values.get(indexOf(names, "ActiveOpens"))),
                Long.parseLong(values.get(indexOf(names, "PassiveOpens"))));
    }

    // sockstat has one "TCP:" line, of alternating names and values. Its tw covers IPv6 too
    private static long timeWaitSockets(Path procNet) {
        var lines = linesOf(procNet.resolve("sockstat"), "TCP:");
        if (lines.size() != 1) {
            throw new IllegalStateException("Expected one TCP: line in sockstat, got " + lines.size());
        }
        var fields = lines.getFirst();
        return Long.parseLong(fields.get(indexOf(fields, "tw") + 1));
    }

    private static List<List<String>> linesOf(Path file, String protocol) {
        try {
            return Files.readAllLines(file).stream()
                    .map(line -> List.of(line.split(" +")))
                    .filter(fields -> fields.getFirst().equals(protocol))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int indexOf(List<String> fields, String name) {
        var index = fields.indexOf(name);
        if (index < 0) {
            throw new IllegalStateException("No " + name + " in " + fields);
        }
        return index;
    }
}
