package io.github.pdkovacs.wsgw.unit;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The logging configuration the gateway is shipped with, rather than the one for tests.
 */
public class BackgroundLoggingTest {

    private final PrintStream stdout = System.out;
    private final ByteArrayOutputStream written = new ByteArrayOutputStream();

    @BeforeEach
    void captureStdout() {
        System.setOut(new PrintStream(written, true, UTF_8));
    }

    @AfterEach
    void restoreStdout() {
        System.setOut(stdout);
    }

    @Test
    @Timeout(30)
    @DisplayName("a burst of DEBUG lines larger than the queue is written in full")
    void losesNoLines() throws Exception {
        int threads = 500;
        int linesPerThread = 100;
        var logback = shippedConfiguration();
        try {
            var logger = logback.getLogger("io.github.pdkovacs.wsgw.unit.BackgroundLoggingTest");
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < threads; i++) {
                    executor.submit(() -> {
                        for (int j = 0; j < linesPerThread; j++) {
                            logger.debug("in the burst");
                        }
                    });
                }
            }
        } finally {
            logback.stop();
        }

        assertThat(linesWith("in the burst")).hasSize(threads * linesPerThread);
    }

    @Test
    @Timeout(30)
    @DisplayName("a logger attached to JSON directly has written its line when the call returns, however long the queue")
    void leavesRoomForSynchronousLogging() throws Exception {
        var logback = shippedConfiguration();
        try {
            var background = (AsyncAppender) logback.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("BACKGROUND");
            // As in the example in logback.xml
            var audit = logback.getLogger("audit");
            audit.setAdditive(false);
            audit.addAppender(background.getAppender("JSON"));
            var ordinary = logback.getLogger("io.github.pdkovacs.wsgw.unit.BackgroundLoggingTest");

            int ordinaryLines = 0;
            int overtakes = 0;
            for (int i = 0; i < 100; i++) {
                for (int j = 0; j < 100; j++) {
                    ordinary.debug("ordinary");
                    ordinaryLines++;
                }
                audit.info("audited {}.", i);
                assertThat(linesWith("audited " + i + ".")).hasSize(1);
                if (linesWith("ordinary").size() < ordinaryLines) {
                    overtakes++;
                }
            }
            // Otherwise the queue was always empty, and the test has shown nothing. Not every time:
            // the background thread may catch up now and then
            assertThat(overtakes).as("audit lines that overtook queued ones").isPositive();
        } finally {
            logback.stop();
        }
    }

    private List<String> linesWith(String text) {
        return written.toString(UTF_8).lines().filter(line -> line.contains(text)).toList();
    }

    private static LoggerContext shippedConfiguration() throws Exception {
        var shipped = Objects.requireNonNull(
                BackgroundLoggingTest.class.getResource("/logback.xml"), "no logback.xml on the classpath");
        var context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        var configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(shipped);
        return context;
    }
}
