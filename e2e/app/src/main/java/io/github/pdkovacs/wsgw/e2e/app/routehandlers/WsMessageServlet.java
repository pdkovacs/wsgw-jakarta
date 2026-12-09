package io.github.pdkovacs.wsgw.e2e.app.routehandlers;

import io.github.pdkovacs.wsgw.e2e.app.conntrack.WsConnections;
import io.github.pdkovacs.wsgw.e2e.common.E2eHeaders;
import io.github.pdkovacs.wsgw.logging.CtxLogger;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.function.Consumer;

public class WsMessageServlet extends HttpServlet {

    private static final CtxLogger logger = CtxLogger.of(WsMessageServlet.class);

    private final WsConnections connectionTracking;
    private final Consumer<String> incWsMessageRequestCounter;

    public WsMessageServlet(WsConnections connectionTracking, Consumer<String> incWsMessageRequestCounter) {
        this.connectionTracking = connectionTracking;
        this.incWsMessageRequestCounter = incWsMessageRequestCounter;
    }

    public void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        incWsMessageRequestCounter.accept(req.getHeader(E2eHeaders.RUN_ID));

        var connectionId = CallbackPaths.connectionId(req);
        if (connectionId.isEmpty()) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        String userId = req.getRemoteUser();
        if (userId == null) {
            resp.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }

        logger.with("userId", userId).info("WsMessageServlet doPost");

        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }
}
