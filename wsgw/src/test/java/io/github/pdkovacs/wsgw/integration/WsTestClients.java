package io.github.pdkovacs.wsgw.integration;

import io.github.pdkovacs.wsgw.WsgwPaths;
import io.github.pdkovacs.wsgw.appward.Request;
import jakarta.websocket.*;
import org.apache.tomcat.websocket.WsWebSocketContainer;
import org.jspecify.annotations.NonNull;
import io.github.pdkovacs.wsgw.logging.CtxLogger;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;

record WebsocketTestClient(String wsgwServer, HttpClient httpClient, TestClientEndpoint testClientEndpoint,
                           WsWebSocketContainer container, Session websocketClientSession,
                           String connectionId, BlockingQueue<Message> messageInbox, Duration pushRequestTimeout) {
    private static final CtxLogger logger = CtxLogger.of(WebsocketTestClient.class);

    public static WebsocketTestClient of(
            String wsgwServer, HttpClient pushClient, TestClientEndpoint testClientEndpoint,
            WsWebSocketContainer container,
            Session websocketClientSession, String connectionId,
            BlockingQueue<Message> messageInbox, Duration pushRequestTimeout) {
        return new WebsocketTestClient(wsgwServer, pushClient,
                testClientEndpoint, container, websocketClientSession, connectionId, messageInbox, pushRequestTimeout);
    }

    // An HTTP connection can die between requests (e.g. Tomcat's idle-connection keep-alive) with
    // no fault of the message itself; one retry on a fresh HTTP connection is standard practice for
    // that class of failure (see java.net.http and Go net/http, which both do this internally
    // for idempotent requests) and is safe here because the client tolerates duplicate delivery
    // (see MessageStressIT.awaitDelivered).
    private static final int PUSH_ATTEMPTS = 2;

    public @NonNull String postMessageFromApp()
            throws IOException, InterruptedException, URISyntaxException {
        final String messageFromApp = "%s from app over %s".formatted(Math.random(), connectionId());
        push(pushRequest().POST(HttpRequest.BodyPublishers.ofString(messageFromApp)).build());
        return messageFromApp;
    }

    public void postMessageFromApp(String message, Charset encoding, String contentType)
            throws IOException, InterruptedException, URISyntaxException {
        postFromApp(HttpRequest.BodyPublishers.ofString(message, encoding), contentType);
    }

    /**
     * @return the HTTP status the gateway answered with
     */
    public int postFromApp(HttpRequest.BodyPublisher body, String contentType)
            throws IOException, InterruptedException, URISyntaxException {
        return push(pushRequest()
                .POST(body)
                .header("Content-Type", contentType)
                .build());
    }

    private HttpRequest.Builder pushRequest() throws URISyntaxException {
        String msgToClientPath = "/%s/%s".formatted(WsgwPaths.MESSAGE_FROM_APP, connectionId);
        String msgToClientUrl = "http://%s%s".formatted(wsgwServer, msgToClientPath);
        return HttpRequest.newBuilder(new URI(msgToClientUrl)).timeout(pushRequestTimeout);
    }

    private int push(HttpRequest request) throws IOException, InterruptedException {
        var tcLoggerr = logger.with("method", "postMessageFromApp").with("connId", connectionId);
        for (int attempt = 1; ; attempt++) {
            try {
                tcLoggerr.debug("Sending request...");
                var response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
                tcLoggerr.debug("Request sent received response: {}", response);
                return response.statusCode();
            } catch (IOException e) {
                if (attempt >= PUSH_ATTEMPTS) {
                    throw e;
                }
                tcLoggerr.with("attempt", attempt).warn("Push failed, retrying on a fresh HTTP connection", e);
            }
        }
    }

    public void sendText(String message) throws IOException {
        websocketClientSession.getBasicRemote().sendText(message);
    }

    // The client closes its WebSocket session; unlike close(), which tears down the whole test client.
    public void closeSession() throws IOException {
        websocketClientSession.close();
    }

    public void close() throws Exception {
        // `close` defaults to new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE,
        // "no reason")
        logger.debug("Closing session...");
        websocketClientSession.close();
        container.destroy();
        // httpClient is shared by all test clients: WsTestClients closes it
    }
}

class WsTestClients implements AutoCloseable {
    final private static CtxLogger logger = CtxLogger.of(WsTestClients.class);

    private final List<WebsocketTestClient> clients = Collections.synchronizedList(new ArrayList<>());
    private final Duration pushRequestTimeout;
    // One push client, so one HTTP connection pool, for all test clients, as an app would have. With a
    // client (and pool) each, every pool keeps HTTP connections up to its own peak concurrency, and the
    // sum outgrows the host's ephemeral port range under MessageStressIT's load.
    private final HttpClient pushClient = Request.createHttpClient();

    WsTestClients(Duration pushRequestTimeout) {
        this.pushRequestTimeout = pushRequestTimeout;
    }

    WebsocketTestClient connect(String wsgwServerName, String[] apiKey) throws Exception {
        return connect(wsgwServerName, apiKey, null);
    }

    WebsocketTestClient connect(String wsgwServerName,
                                String[] apiKey,
                                CountDownLatch readyLatch) throws Exception {
        // createConnectWebsocketClient already registers the client for teardown, so don't add twice.
        return createConnectWebsocketClient(wsgwServerName, apiKey, readyLatch);
    }

    @Override
    public void close() {
        logger.debug("Closing all test clients...");
        for (var c : clients) {
            try {
                c.close();
            } catch (Exception e) {
                logger.warn("client close failed", e);
            }
        }
        clients.clear();
        pushClient.shutdownNow();
    }

    private WebsocketTestClient createConnectWebsocketClient(
            String wsgwServerName,
            String[] apiKey,
            CountDownLatch readyLatch) throws Exception {
        URI connectURI = URI.create("ws://%s".formatted(wsgwServerName.concat(WsgwPaths.CONNECT_FROM_CLIENT)));
        WebSocketContainer container = ContainerProvider.getWebSocketContainer(); // ← Tomcat's client impl
        var messageInbox = new LinkedBlockingQueue<Message>();
        TestClientEndpoint testClientEndpoint = new TestClientEndpoint(messageInbox);
        // To exercise the auth path in tests, attach handshake headers with a client
        // Configurator:
        var futureConnectionId = new CompletableFuture<String>();
        var cfg = ClientEndpointConfig.Builder.create()
                .configurator(new ClientEndpointConfig.Configurator() {
                    @Override
                    public void beforeRequest(Map<String, List<String>> headers) {
                        headers.put(apiKey[0], List.of(apiKey[1])); // app checks header[name]==value
                    }

                    @Override
                    public void afterResponse(HandshakeResponse hr) {
                        var connectionId = hr.getHeaders().get(WsgwPaths.CONNECTION_ID_HEADER_KEY).getFirst();
                        futureConnectionId.complete(connectionId);
                        logger.debug("ClientEndpointConfig.Configurator after handshake done");
                    }
                }).build();
        // Increase the client handshake timeout, to increase the patience of the client to wait for the Upgrade
        // request to return a meaningful result:
        // cfg.getUserProperties().put("org.apache.tomcat.websocket.IO_TIMEOUT_MS", "30000");

        Session session = container.connectToServer(testClientEndpoint, cfg, connectURI);
        // connectToServer returns only after onOpen has run, so the session is ready
        // here — no latch needed.
        var wsTestClient = WebsocketTestClient.of(
                wsgwServerName, pushClient, testClientEndpoint, (WsWebSocketContainer) container, session,
                futureConnectionId.get(), messageInbox, pushRequestTimeout);
        // A first push round trip before handing the client out: the gateway has registered the
        // connection and delivers to it
        wsTestClient.postMessageFromApp();
        wsTestClient.messageInbox().take();

        clients.add(wsTestClient);

        if (readyLatch != null) {
            readyLatch.countDown();
        }

        return wsTestClient;
    }

    public List<WebsocketTestClient> getClients() {
        return clients;
    }
}

class TestClientEndpoint extends Endpoint {
    private static final CtxLogger logger = CtxLogger.of(TestClientEndpoint.class);
    final BlockingQueue<Message> messageInbox;

    Session session;
    volatile boolean sessionClosed = false;

    public TestClientEndpoint(BlockingQueue<Message> messageInbox) {
        this.messageInbox = messageInbox;
    }

    @Override
    public void onOpen(Session session, EndpointConfig endpointConfig) {
        this.session = session;
        // Don't convert this interface to lambda. The lambda is not a drop-in equivalent for generic functional
        // interfaces when the implementor relies on getGenericInterfaces() / getGenericSuperclass() reflection — which
        // the Jakarta WS container does internally to wire message dispatch.
        this.session.addMessageHandler(new MessageHandler.Whole<String>() {
            @Override
            public void onMessage(String message) {
                try {
                    logger.debug("Message received and added to inbox: {}", message);
                    messageInbox.put(new Message.Text(message));
                } catch (InterruptedException e) {
                    logger.error("Interrupted while putting message to inbox", e);
                }
            }
        });
    }

    @Override
    public void onClose(Session session, CloseReason closeReason) {
        // Signal stream-end so a blocked messageInbox().take() unparks instead of
        // hanging until the test's @Timeout fires.
        try {
            logger.debug("Closing session {} with reason {}...", session.getId(), closeReason);
            messageInbox.put(Message.EndOfStream.INSTANCE);
        } catch (InterruptedException e) {
            logger.error("Interrupted while putting EndOfStream to inbox", e);
        } finally {
            sessionClosed = true;
        }
    }
}
