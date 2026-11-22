package io.github.pdkovacs.wsgw.e2e.app.routehandlers;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.pdkovacs.wsgw.e2e.app.service.MessageSender;
import io.github.pdkovacs.wsgw.e2e.common.dto.E2EMessage;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.List;
import java.util.function.BiConsumer;

public class BulkMessagesServlet extends HttpServlet {

    private static final CtxLogger logger = CtxLogger.of(BulkMessagesServlet.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<E2EMessage>> MESSAGE_LIST = new TypeReference<>() {
    };

    private final MessageSender messageSender;
    private final BiConsumer<Integer, String> incMessageRequestCounter;

    public BulkMessagesServlet(MessageSender messageSender, BiConsumer<Integer, String> incMessageRequestCounter) {
        this.messageSender = messageSender;
        this.incMessageRequestCounter = incMessageRequestCounter;
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        final List<E2EMessage> messages;
        try {
            messages = MAPPER.readValue(req.getInputStream(), MESSAGE_LIST);
        } catch (JacksonException e) {
            resp.sendError(HttpServletResponse.SC_BAD_REQUEST, "body should be a JSON array of messages");
            return;
        }
        if (messages == null || messages.isEmpty()) { // a literal "null" body
            resp.sendError(HttpServletResponse.SC_BAD_REQUEST, "body should be a non-empty JSON array of messages");
            return;
        }

        incMessageRequestCounter.accept(messages.size(), messages.getFirst().runId());

        try {
            messageSender.sendAll(messages);
            resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
        } catch (Exception e) {
            logger.error("Exception in BulkMessagesServlet", e);
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }
}
