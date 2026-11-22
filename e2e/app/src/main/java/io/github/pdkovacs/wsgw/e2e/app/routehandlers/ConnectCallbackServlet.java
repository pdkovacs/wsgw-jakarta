package io.github.pdkovacs.wsgw.e2e.app.routehandlers;

import io.github.pdkovacs.wsgw.e2e.app.conntrack.WsConnections;
import io.github.pdkovacs.wsgw.e2e.common.E2eHeaders;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.function.Consumer;

public class ConnectCallbackServlet extends HttpServlet {

    private final WsConnections connectionTracking;
    private final Consumer<String> incConnectRequestCounter;

    public ConnectCallbackServlet(WsConnections connectionTracking, Consumer<String> incConnectRequestCounter) {
        this.connectionTracking = connectionTracking;
        this.incConnectRequestCounter = incConnectRequestCounter;
    }

    public void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        incConnectRequestCounter.accept(req.getHeader(E2eHeaders.RUN_ID));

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

        connectionTracking.addConnection(userId, connectionId.get());
        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }
}
