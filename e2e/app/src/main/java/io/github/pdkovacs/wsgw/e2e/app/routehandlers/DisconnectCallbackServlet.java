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

public class DisconnectCallbackServlet extends HttpServlet {

    private static final CtxLogger logger = CtxLogger.of(DisconnectCallbackServlet.class);

    private final WsConnections connectionTracking;
    private final Consumer<String> incDisconnectRequestCounter;

    public DisconnectCallbackServlet(WsConnections connectionTracking, Consumer<String> incDisconnectRequestCounter) {
        this.connectionTracking = connectionTracking;
        this.incDisconnectRequestCounter = incDisconnectRequestCounter;
    }

    public void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        incDisconnectRequestCounter.accept(req.getHeader(E2eHeaders.RUN_ID));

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

        // Not an error: a push that got "not found" may have removed it already
        if (!connectionTracking.removeConnection(userId, connectionId.get())) {
            logger.with("userId", userId).with("connectionId", connectionId.get())
                    .debug("disconnected connection was not tracked");
        }
        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }
}
