package io.github.pdkovacs.wsgw.web;

import org.apache.catalina.startup.Tomcat;

import java.nio.file.Path;

public final class EmbeddedTomcat {

    private EmbeddedTomcat() {
    }

    /**
     * A Tomcat handling requests on virtual threads, keeping HTTP connections open for any
     * number of requests.
     *
     * <p>Not started: the caller adds its context, filters and servlets first.
     */
    public static Tomcat create(Path baseDir, int port) {
        var tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toAbsolutePath().toString());
        tomcat.setPort(port);
        tomcat.getConnector().setProperty("useVirtualThreads", "true"); // ← keeps the VT-blocking model
        // Fail the start when the port can't be bound: Tomcat's default only logs it
        tomcat.getConnector().setThrowOnFailure(true);
        // Tomcat's default (100) closes each HTTP connection after its 100th request, leaving a
        // TIME_WAIT socket behind per close: thousands under sustained load
        tomcat.getConnector().setProperty("maxKeepAliveRequests", "-1");
        // Room for a burst of new connections waiting to be accepted: when Tomcat's default (100) overflows,
        // clients retry only a second later
        tomcat.getConnector().setProperty("acceptCount", "1024");

        return tomcat;
    }
}
