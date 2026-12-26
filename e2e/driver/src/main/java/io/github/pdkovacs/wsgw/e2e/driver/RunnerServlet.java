package io.github.pdkovacs.wsgw.e2e.driver;

import io.github.pdkovacs.wsgw.e2e.driver.service.PerRunParams;
import io.github.pdkovacs.wsgw.e2e.driver.service.TestRunner;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.time.Duration;

public class RunnerServlet extends HttpServlet {

    public static final String PATH = "/run";

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private static final CtxLogger logger = CtxLogger.of(RunnerServlet.class);
    private static final int DEFAULT_MESSAGE_SEND_CHUNK_SIZE = 1;

    private final TestRunner testRunner;

    public RunnerServlet(TestRunner testRunner) {
        this.testRunner = testRunner;
    }

    private static final String HELP = """
            POST /run starts a test run and answers 202 with the run's id. With wait=true, it answers when the run is
            over, whatever its outcome, with 200 and the id.

            Query parameters:
              user-count            required; number of users, 1..number of configured credentials
              message-count         optional; number of messages, default: user-count
              timeout               optional; Go style (30s, 5m, 1h30m, 250ms) or ISO-8601 (PT5M); default: 5s
              message-send-chunk-size
                                    optional; messages sent per chunk, default: 1
              wait                  optional; true or false, default: false

            Examples (credentials as configured in E2EDRV_PASSWORD_CREDENTIALS):
              curl -i -u test:test -X POST 'http://HOST:8080/run?user-count=1'
              curl -i -u test:test -X POST 'http://HOST:8080/run?user-count=2&message-count=10&timeout=2m'

            GET /run shows this help.
            """;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        resp.setContentType("text/plain");
        resp.setCharacterEncoding("UTF-8");
        resp.getWriter().write(HELP);
    }

    private static void badRequest(HttpServletResponse resp, String message) throws IOException {
        resp.sendError(HttpServletResponse.SC_BAD_REQUEST, message + " (GET /run shows the usage)");
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        final int userCount;
        try {
            userCount = Integer.parseInt(req.getParameter("user-count"));
        } catch (NumberFormatException e) { // also thrown for a missing parameter (null)
            badRequest(resp, "user-count must be an integer");
            return;
        }

        final int messageCount;
        String messageCountParam = req.getParameter("message-count");
        try {
            // One message per user unless asked otherwise
            messageCount = messageCountParam == null ? userCount : Integer.parseInt(messageCountParam);
        } catch (NumberFormatException e) {
            badRequest(resp, "message-count must be an integer");
            return;
        }

        final Duration timeout;
        try {
            String timeoutParam = req.getParameter("timeout");
            timeout = timeoutParam == null ? DEFAULT_TIMEOUT : DurationParam.parse(timeoutParam);
        } catch (IllegalArgumentException e) {
            badRequest(resp, "timeout must be a duration like 30s, 5m or PT5M");
            return;
        }

        final int messageSendChunkSize;
        final String messageSendChunkSizeParam = req.getParameter("message-send-chunk-size");
        try {
            messageSendChunkSize = messageSendChunkSizeParam == null ? DEFAULT_MESSAGE_SEND_CHUNK_SIZE : Integer.parseInt(messageSendChunkSizeParam);
        } catch (NumberFormatException e) {
            badRequest(resp, "Invalid message-send-chunk-size %s".formatted(messageSendChunkSizeParam));
            return;
        }

        final String waitParam = req.getParameter("wait");
        if (waitParam != null && !waitParam.equals("true") && !waitParam.equals("false")) {
            badRequest(resp, "wait must be true or false");
            return;
        }

        try {
            String runId = testRunner.createStartTestRun(
                    new PerRunParams(userCount, messageCount, messageSendChunkSize, timeout));
            int status = HttpServletResponse.SC_ACCEPTED;
            if ("true".equals(waitParam)) {
                testRunner.waitForTestRun(runId);
                status = HttpServletResponse.SC_OK;
            }
            resp.setContentType("text/plain");
            resp.setCharacterEncoding("UTF-8");
            resp.setStatus(status);
            resp.getWriter().write(runId);
        } catch (IllegalArgumentException e) {
            badRequest(resp, e.getMessage());
        } catch (IllegalStateException e) {
            resp.sendError(HttpServletResponse.SC_CONFLICT, e.getMessage());
        } catch (InterruptedException e) { // while waiting for the run
            Thread.currentThread().interrupt();
            resp.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "The driver is stopping");
        } catch (Exception e) {
            logger.error("Exception in RunnerServlet", e);
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }
}
