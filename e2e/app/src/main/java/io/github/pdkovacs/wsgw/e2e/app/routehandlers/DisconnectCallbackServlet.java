package io.github.pdkovacs.wsgw.e2e.app.routehandlers;

import io.github.pdkovacs.wsgw.e2e.common.E2eHeaders;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.function.Consumer;

public class DisconnectCallbackServlet extends HttpServlet {

    private final Consumer<String> incDisconnectRequestCounter;

    public DisconnectCallbackServlet(Consumer<String> incDisconnectRequestCounter) {
        this.incDisconnectRequestCounter = incDisconnectRequestCounter;
    }

    public void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        incDisconnectRequestCounter.accept(req.getHeader(E2eHeaders.RUN_ID));
    }
}
