package io.github.pdkovacs.wsgw.web;

import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.http2.Http2Protocol;

import java.nio.file.Path;

public final class EmbeddedTomcat {

    private static final int H2_MAX_CONCURRENT_STREAMS = 2000;

    private EmbeddedTomcat() {
    }

    /**
     * A Tomcat handling requests on virtual threads, with h2c advertised on its connector.
     * h2c is client-opt-in: HTTP/1.1 callers and the WebSocket handshake are unaffected,
     * since they never send the h2c upgrade tokens.
     *
     * <p>Not started: the caller adds its context, filters and servlets first.
     */
    public static Tomcat create(Path baseDir, int port) {
        var tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toAbsolutePath().toString());
        tomcat.setPort(port);
        tomcat.getConnector().setProperty("useVirtualThreads", "true"); // ← keeps the VT-blocking model

        var http2Protocol = new Http2Protocol();
        // Per HTTP/2 connection: how many streams may be open, and how many of them may hold a request thread
        http2Protocol.setMaxConcurrentStreams(H2_MAX_CONCURRENT_STREAMS);
        http2Protocol.setMaxConcurrentStreamExecution(H2_MAX_CONCURRENT_STREAMS);
        tomcat.getConnector().addUpgradeProtocol(http2Protocol);

        return tomcat;
    }
}
