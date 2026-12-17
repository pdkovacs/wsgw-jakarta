package io.github.pdkovacs.wsgw.e2e.driver;

import io.github.pdkovacs.wsgw.e2e.common.auth.BasicAuthHttpFilter;
import io.github.pdkovacs.wsgw.e2e.common.auth.BasicAuthenticator;
import io.github.pdkovacs.wsgw.e2e.driver.service.TestRunner;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import io.github.pdkovacs.wsgw.version.VersionServlet;
import io.github.pdkovacs.wsgw.web.EmbeddedTomcat;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.startup.Tomcat;

import java.net.http.HttpClient;
import java.util.Set;

import static io.github.pdkovacs.wsgw.web.TomcatFilters.addFilter;

public class Driver {
    private static final CtxLogger logger = CtxLogger.of(Driver.class);

    private final Config driverConfig;
    private final HttpClient httpClient;
    private final MeterRegistry meterRegistry;

    private Tomcat tomcat;
    private TestRunner testRunner;

    Driver(Config driverConfig, MeterRegistry meterRegistry) {
        this.driverConfig = driverConfig;
        this.httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        this.meterRegistry = meterRegistry;
    }

    int start() throws LifecycleException {
        tomcat = EmbeddedTomcat.create(driverConfig.getBaseDir(), driverConfig.getServerPort());

        Context ctx = tomcat.addContext("", null);

        var authenticator = new BasicAuthenticator(driverConfig.getPasswordCredentials());
        var authnFilter = new BasicAuthHttpFilter(authenticator, Set.of("get-version"));
        addFilter(ctx, authnFilter, "/*");

        // unknown paths get 401 instead of 404, so an unauthenticated caller can't tell which paths exist
        Tomcat.addServlet(ctx, "default", new org.apache.catalina.servlets.DefaultServlet());
        ctx.addServletMappingDecoded("/", "default");

        Tomcat.addServlet(ctx, "get-version", new VersionServlet(Driver.class)).addMapping(VersionServlet.PATH);
        testRunner = new TestRunner(
                httpClient,
                driverConfig.getWsgwServer(),
                driverConfig.getAppServiceUrl(),
                driverConfig.getPasswordCredentials(),
                driverConfig.getSenderCredentials(),
                Monitoring.micrometer(meterRegistry));
        Tomcat.addServlet(ctx, "run", new RunnerServlet(testRunner))
                .addMapping(RunnerServlet.PATH);
        Tomcat.addServlet(ctx, "stop", new StopperServlet(testRunner))
                .addMapping(RunnerServlet.PATH + "/*");

        tomcat.start();
        return tomcat.getConnector().getLocalPort();
    }

    // Blocks until stop(). Tomcat's connector threads are daemons, so a main() that
    // returns right after start() lets the JVM exit
    void await() {
        tomcat.getServer().await();
    }

    void stop() {
        try {
            testRunner.stopTestRun(false);
            logger.info("Stopping Tomcat...");
            tomcat.stop();
            logger.info("Tomcat stopped");
            tomcat.destroy();
        } catch (LifecycleException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            logger.info("Interrupted while waiting for Tomcat to stop");
        }
    }
}
