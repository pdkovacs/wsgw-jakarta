package io.github.pdkovacs.wsgw.integration;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.pdkovacs.wsgw.logging.CtxLogger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

public class MessageIT {

    private static final CtxLogger logger = CtxLogger.of(MessageIT.class);

    // How long sendReceiveMessagesFromAppMultipleClients takes to reach full push concurrency
    private static final Duration PUSH_RAMP_UP = Duration.ofSeconds(2);

    final WsgwTestContext wsgwTestContext = new WsgwTestContext();

    @BeforeEach
    public void setUp(@TempDir Path tempDir) throws Exception {
        wsgwTestContext.setUp(tempDir);
    }

    @AfterEach
    public void tearDown() throws Exception {
        wsgwTestContext.tearDown();
    }

    @Test
    @Timeout(3)
    void relaysAMessageToApp() throws Exception {
        String wsgwServerName = wsgwTestContext.getWsgwServerName();
        String connId = this.wsgwTestContext.connectionIdGeneratorMock.roll();
        var wsTestClient = wsgwTestContext.wsTestClients.connect(wsgwServerName, wsgwTestContext.fakeAppConfig.getApiKey());

        final String messageToApp = sendMessageFromClientToApp(wsTestClient, connId);

        assertMessageToApp(connId, messageToApp);
    }

    @Test
    @Timeout(3)
    void sendsAMessageToClient() {
        try {
            String wsgwServerName = wsgwTestContext.getWsgwServerName();
            String connId = this.wsgwTestContext.connectionIdGeneratorMock.roll();
            var wsTestClient = wsgwTestContext.wsTestClients.connect(wsgwServerName, wsgwTestContext.fakeAppConfig.getApiKey());

            var messageFromApp = wsTestClient.postMessageFromApp();
            assertMessageToClient(wsTestClient, messageFromApp);
        } catch (Exception e) {
            logger.error("Exception occurred during sending a message", e);
            throw new RuntimeException(e);
        }
    }

    @Test
    @Timeout(3)
    void deliversAPushUnchanged() throws Exception {
        this.wsgwTestContext.connectionIdGeneratorMock.roll();
        var wsTestClient = wsgwTestContext.wsTestClients.connect(
                wsgwTestContext.getWsgwServerName(), wsgwTestContext.fakeAppConfig.getApiKey());
        var accentsAndLineBreaks = "árvíztűrő €\r\nsecond line\n\n";

        wsTestClient.postMessageFromApp(accentsAndLineBreaks, UTF_8, "application/json");

        assertMessageToClient(wsTestClient, accentsAndLineBreaks);
    }

    @Test
    @Timeout(3)
    void decodesAPushWithTheCharsetItNames() throws Exception {
        this.wsgwTestContext.connectionIdGeneratorMock.roll();
        var wsTestClient = wsgwTestContext.wsTestClients.connect(
                wsgwTestContext.getWsgwServerName(), wsgwTestContext.fakeAppConfig.getApiKey());

        wsTestClient.postMessageFromApp("árvíz", ISO_8859_1, "text/plain; charset=ISO-8859-1");

        assertMessageToClient(wsTestClient, "árvíz");
    }

    @Test
    @Timeout(3)
    void refusesAPushAboveTheSizeLimit() throws Exception {
        this.wsgwTestContext.connectionIdGeneratorMock.roll();
        var wsTestClient = wsgwTestContext.wsTestClients.connect(
                wsgwTestContext.getWsgwServerName(), wsgwTestContext.fakeAppConfig.getApiKey());
        var tooLarge = new byte[wsgwTestContext.wsgwConfig.getMaxPushBytes() + 1];
        var withLength = HttpRequest.BodyPublishers.ofByteArray(tooLarge);
        var inChunks = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(tooLarge));

        assertThat(wsTestClient.postFromApp(withLength, "text/plain")).isEqualTo(413);
        assertThat(wsTestClient.postFromApp(inChunks, "text/plain")).isEqualTo(413);

        // The client has received nothing of the two, and its connection still works
        assertMessageToClient(wsTestClient, wsTestClient.postMessageFromApp());
    }

    @Test
    @Timeout(3)
    void deliversAPushSentInChunks() throws Exception {
        this.wsgwTestContext.connectionIdGeneratorMock.roll();
        var wsTestClient = wsgwTestContext.wsTestClients.connect(
                wsgwTestContext.getWsgwServerName(), wsgwTestContext.fakeAppConfig.getApiKey());
        var inChunks = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream("árvíz".getBytes(UTF_8)));

        assertThat(wsTestClient.postFromApp(inChunks, "text/plain")).isEqualTo(200);

        assertMessageToClient(wsTestClient, "árvíz");
    }

    @Test
    @Timeout(3)
    void sendReceiveAMessageFromAppSingleClientOneOff() {
        try {
            String wsgwServerName = wsgwTestContext.getWsgwServerName();
            String connId = this.wsgwTestContext.connectionIdGeneratorMock.roll();
            var wsTestClient = wsgwTestContext.wsTestClients.connect(wsgwServerName, wsgwTestContext.fakeAppConfig.getApiKey());

            final String messageSentToApp = sendMessageFromClientToApp(wsTestClient, connId);
            final String messageSentToClient = wsTestClient.postMessageFromApp();

            assertMessageToApp(connId, messageSentToApp);
            assertMessageToClient(wsTestClient, messageSentToClient);
        } catch (Exception e) {
            logger.error("Exception occurred during sending a message", e);
            throw new RuntimeException(e);
        }
    }

    @Test
    @Timeout(3)
    void sendReceiveMessagesFromAppSingleClient() throws Exception {
        int nrMessagesToSend = 100;

        String wsgwServerName = wsgwTestContext.getWsgwServerName();
        String connId = this.wsgwTestContext.connectionIdGeneratorMock.roll();
        var wsTestClient = wsgwTestContext.wsTestClients.connect(wsgwServerName, wsgwTestContext.fakeAppConfig.getApiKey());

        final Collection<String> messagesSentToApp = new ConcurrentLinkedQueue<>();
        final Collection<String> messagesSentToClient = new ConcurrentLinkedQueue<>();

        var firstError = new AtomicReference<Throwable>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final Consumer<Callable<Boolean>> sendMessage = callable -> {
                try {
                    callable.call();
                } catch (Throwable tbl) {
                    if (firstError.compareAndSet(null, tbl)) {
                        executor.shutdownNow(); // interrupt the in-flight siblings
                    }
                }
            };

            for (int i = 0; i < nrMessagesToSend; i++) {
                executor.submit(() -> messagesSentToClient.add(wsTestClient.postMessageFromApp()));
            }

            // We're sending the messages to the application over the client websocket in (blocking) sequence in one
            // single task, because we would have to synchronize the individual calls on the remote client instance
            // anyway:
            executor.submit(() -> {
                for (int i = 0; i < nrMessagesToSend; i++) {
                    sendMessage.accept(() -> messagesSentToApp.add(sendMessageFromClientToApp(wsTestClient, connId)));
                }
            });
        }
        var err = firstError.get();
        if (err != null) {
            throw new AssertionError("send failed under load", err);
        }
        wsTestClient.closeSession();

        assertMessagesToApp(connId, nrMessagesToSend, List.copyOf(messagesSentToApp));
        assertMessagesToClient(wsTestClient, nrMessagesToSend, List.copyOf(messagesSentToClient));
    }

    @Test
    @Timeout(10)
    void sendReceiveMessagesFromAppMultipleClients() throws Exception {
        final var tcLogger = logger.with("method", "sendReceiveMessagesFromAppMultipleClients");

        int nrClients = 100;
        int nrMessagesToSend = 100;

        String wsgwServerName = wsgwTestContext.getWsgwServerName();
        var testClients = wsgwTestContext.wsTestClients;

        record ClientTestCtx(
                WebsocketTestClient testClient,
                Collection<String> messagesSentToApp,
                Collection<String> messagesSentToClient
        ) {
        }

        final Collection<ClientTestCtx> processedClientContexts = new ConcurrentLinkedQueue<>();

        var firstError = new AtomicReference<Throwable>();
        // Every push may be in flight at once, but that concurrency is reached over PUSH_RAMP_UP rather
        // than at a single instant (see RampedSemaphore)
        try (var pushRamp = new RampedSemaphore(nrClients * nrMessagesToSend, PUSH_RAMP_UP);
             var topExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            final BlockingQueue<ClientTestCtx> clientContextsToStart = new LinkedBlockingQueue<>();

            final Callable<Boolean> createWsConnection = () -> {
                WebsocketTestClient wsTestClient = testClients.connect(wsgwServerName, wsgwTestContext.fakeAppConfig.getApiKey());
                final Collection<String> messagesSentToApp = new ConcurrentLinkedQueue<>();
                final Collection<String> messagesSentToClient = new ConcurrentLinkedQueue<>();
                clientContextsToStart.put(new ClientTestCtx(wsTestClient, messagesSentToApp, messagesSentToClient));
                return true;
            };

            final BiConsumer<ExecutorService, Callable<Boolean>> submitErrorChecked = (executor, callable) -> executor.submit(() -> {
                try {
                    callable.call();
                } catch (Throwable tbl) {
                    tcLogger.error("Error", tbl);
                    if (firstError.compareAndSet(null, tbl)) {
                        executor.shutdownNow(); // interrupt the in-flight siblings
                    }
                }
            });

            final Supplier<Boolean> noImpeds = () -> firstError.get() == null && !Thread.currentThread().isInterrupted();

            final Function<ClientTestCtx, Boolean> sendMessages = clientTestCtx -> {
                try (var sendMessageExeuctor = Executors.newVirtualThreadPerTaskExecutor()) {
                    processedClientContexts.add(clientTestCtx);
                    var wsTestClient = clientTestCtx.testClient();
                    var connId = wsTestClient.connectionId();
                    var messagesSentToClient = clientTestCtx.messagesSentToClient();
                    for (int i = 0; i < nrMessagesToSend && noImpeds.get(); i++) {
                        submitErrorChecked.accept(
                                sendMessageExeuctor,
                                () -> {
                                    pushRamp.acquire();
                                    try {
                                        final String messageFromApp = wsTestClient.postMessageFromApp();
                                        messagesSentToClient.add(messageFromApp);
                                    } finally {
                                        pushRamp.release();
                                    }
                                    return true;
                                }
                        );
                    }

                    var messagesSentToApp = clientTestCtx.messagesSentToApp();
                    // We're sending the messages to the application over the client websocket in (blocking) sequence in one
                    // single task, because we would have to synchronize the individual calls on the remote client instance
                    // anyway:
                    submitErrorChecked.accept(sendMessageExeuctor, () -> {
                        for (int i = 0; i < nrMessagesToSend && noImpeds.get(); i++) {
                            messagesSentToApp.add(sendMessageFromClientToApp(wsTestClient, connId));
                        }
                        return true;
                    });
                }
                return true;
            };

            for (int i = 0; i < nrClients && noImpeds.get(); i++) {
                submitErrorChecked.accept(topExecutor, createWsConnection);
            }
            for (int i = 0; i < nrClients && noImpeds.get(); i++) {
                tcLogger.debug("Taking client context to start...");
                var clientCtx = clientContextsToStart.take();
                tcLogger.debug("Client context to start {}", clientCtx.testClient.connectionId());
                submitErrorChecked.accept(topExecutor, () -> sendMessages.apply(clientCtx));
            }
        }
        var err = firstError.get();
        if (err != null) {
            throw new AssertionError("send failed under load", err);
        }

        for (ClientTestCtx clientCtx : processedClientContexts) {
            var wsTestClient = clientCtx.testClient();
            wsTestClient.closeSession();

            var messagesSentToClient = clientCtx.messagesSentToClient();
            var messagesSentToApp = clientCtx.messagesSentToApp();
            assertMessagesToApp(wsTestClient.connectionId(), nrMessagesToSend, List.copyOf(messagesSentToApp));
            assertMessagesToClient(wsTestClient, nrMessagesToSend, List.copyOf(messagesSentToClient));
        }
    }

    private static @NonNull String sendMessageFromClientToApp(WebsocketTestClient wsTestClient, String connId)
            throws IOException {
        final String messageToApp = "%s from client over %s".formatted(Math.random(), connId);
        wsTestClient.sendText(messageToApp);
        logger.debug("Message sent to app over {}: {}", connId, messageToApp);
        return messageToApp;
    }

    private void assertMessageToApp(String connId, String messageToApp) throws InterruptedException {
        Message msgReceivedByApp = wsgwTestContext.getAppInbox(connId).take();
        String text = switch (msgReceivedByApp) {
            case Message.Text(String t) -> t;
            case Message.EndOfStream _ -> fail("Expected message %s, got EndOfStream".formatted(messageToApp));
        };
        assertThat(text).isEqualTo(messageToApp);
    }

    private void assertMessagesToApp(String connId, int numberOfMessages, List<String> messagesSentToApp) throws InterruptedException {
        assert connId != null;
        assertThat(messagesSentToApp.size()).isEqualTo(numberOfMessages);
        Set<String> received = new HashSet<>();
        var inboxQueue = wsgwTestContext.getAppInbox(connId);
        while (inboxQueue.take() instanceof Message.Text(String text)) {
            received.add(text);
        }
        assertThat(received).isEqualTo(new HashSet<>(messagesSentToApp));
    }

    private static void assertMessageToClient(WebsocketTestClient wsTestClient, String messageFromApp)
            throws InterruptedException {
        var msgReceivedByClient = wsTestClient.messageInbox().take();
        String text = switch (msgReceivedByClient) {
            case Message.Text(String t) -> t;
            case Message.EndOfStream _ -> fail("Expected message %s, got EndOfStream".formatted(msgReceivedByClient));
        };
        assertThat(text).isEqualTo(messageFromApp);
    }

    private void assertMessagesToClient(WebsocketTestClient wsTestClient, int numberOfMessages, List<String> messagesSentToClient)
            throws InterruptedException {
        assertThat(messagesSentToClient.size()).isEqualTo(numberOfMessages);
        Set<String> received = new HashSet<>();
        var inboxQueue = wsTestClient.messageInbox();
        while (inboxQueue.take() instanceof Message.Text(String text)) {
            received.add(text);
        }
        assertThat(received).isEqualTo(new HashSet<>(messagesSentToClient));
    }
}
