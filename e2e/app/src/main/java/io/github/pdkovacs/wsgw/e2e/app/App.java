package io.github.pdkovacs.wsgw.e2e.app;

import io.github.pdkovacs.wsgw.AppPaths;
import io.github.pdkovacs.wsgw.e2e.app.conntrack.TimedWsConnections;
import io.github.pdkovacs.wsgw.e2e.app.conntrack.WsConnections;
import io.github.pdkovacs.wsgw.e2e.app.conntrack.WsConnectionsFactory;
import io.github.pdkovacs.wsgw.e2e.app.routehandlers.BulkMessagesServlet;
import io.github.pdkovacs.wsgw.e2e.app.routehandlers.ConnectCallbackServlet;
import io.github.pdkovacs.wsgw.e2e.app.routehandlers.DisconnectCallbackServlet;
import io.github.pdkovacs.wsgw.e2e.app.routehandlers.Monitoring;
import io.github.pdkovacs.wsgw.e2e.app.service.MessageSender;
import io.github.pdkovacs.wsgw.e2e.app.service.WsgwClient;
import io.github.pdkovacs.wsgw.e2e.common.E2eAppPaths;
import io.github.pdkovacs.wsgw.e2e.common.auth.BasicAuthHttpFilter;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import io.github.pdkovacs.wsgw.version.VersionServlet;
import io.github.pdkovacs.wsgw.web.EmbeddedTomcat;
import io.github.pdkovacs.wsgw.e2e.common.auth.BasicAuthenticator;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.startup.Tomcat;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;

import static io.github.pdkovacs.wsgw.e2e.app.ApiRoutes.bindApiRoutes;
import static io.github.pdkovacs.wsgw.web.TomcatFilters.addFilter;

public class App {
    private static final CtxLogger logger = CtxLogger.of(App.class);
    private static final Logger log = LoggerFactory.getLogger(App.class);

    private final Config config;
    private final HttpClient httpClient;
    private final MeterRegistry meterRegistry;

    private Tomcat tomcat;
    private WsConnections wsConnections;
    private MessageSender messageSender;

    public App(Config config, MeterRegistry meterRegistry) {
        this.config = config;
        this.meterRegistry = meterRegistry;
        // Iter 2: flip to HTTP_2 when h2c parity is wired up.
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public int start() throws LifecycleException {
        tomcat = EmbeddedTomcat.create(config.getBaseDir(), config.getServerPort());

        Context ctx = tomcat.addContext("", null);

        Tomcat.addServlet(ctx, "get-version", new VersionServlet(ApiRoutes.class))
                .addMapping(VersionServlet.PATH);

        var authenticator = new BasicAuthenticator(config.getPasswordCredentials());
        var authnFilter = new BasicAuthHttpFilter(authenticator, Set.of("get-version"));
        addFilter(ctx, authnFilter, "/*");

        bindApiRoutes(config, ctx);
        
        wsConnections = new TimedWsConnections(
                WsConnectionsFactory.wsConnections(config),
                config.getConnectionTracking().wireName(),
                meterRegistry);
        var monitoring = Monitoring.micrometer(meterRegistry);

        var connectCallbackServlet = new ConnectCallbackServlet(wsConnections, monitoring.incConnectRequestCounter());
        Tomcat.addServlet(ctx, "connect-callback", connectCallbackServlet)
                .addMapping(AppPaths.CONNECT_FROM_WSGW + "/*");
        var disconnectCallbackServlet = new DisconnectCallbackServlet(wsConnections, monitoring.incDisconnectRequestCounter());
        Tomcat.addServlet(ctx, "disconnect-callback", disconnectCallbackServlet)
                .addMapping(AppPaths.DISCONNECTED_FROM_WSGW + "/*");

        messageSender = new MessageSender(
                wsConnections,
                new WsgwClient(httpClient, config.getWsgwServer()),
                MessageSender.Monitoring.micrometer(meterRegistry));
        var bulkMessageSendService = new BulkMessagesServlet(messageSender, monitoring.incMessageRequestCounter());
        Tomcat.addServlet(ctx, "messages-in-bulk", bulkMessageSendService)
                .addMapping(E2eAppPaths.BULK_SEND_MESSAGES);

        // unknown paths get 401 instead of 404, so an unauthenticated caller can't tell which paths exist
        Tomcat.addServlet(ctx, "default", new org.apache.catalina.servlets.DefaultServlet());
        ctx.addServletMappingDecoded("/", "default");

        tomcat.start();
        return tomcat.getConnector().getLocalPort();
    }

    // Blocks until stop(). Tomcat's connector threads are daemons, so a main() that
    // returns right after start() lets the JVM exit
    public void await() {
        tomcat.getServer().await();
    }

    public void stop() {
        try {
            logger.info("Stopping Tomcat...");
            tomcat.stop();
            logger.info("Tomcat stopped");
            tomcat.destroy();
        } catch (LifecycleException e) {
            throw new RuntimeException(e);
        } finally {
            // After Tomcat: no request can reach the sender any more
            if (messageSender != null) {
                messageSender.close();
            }
            // After the sender, whose fan-out tasks read the tracker
            if (wsConnections != null) {
                wsConnections.close();
            }
        }
    }
}
