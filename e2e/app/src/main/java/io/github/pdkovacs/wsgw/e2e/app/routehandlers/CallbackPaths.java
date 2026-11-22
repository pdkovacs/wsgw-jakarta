package io.github.pdkovacs.wsgw.e2e.app.routehandlers;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Optional;

final class CallbackPaths {

    private CallbackPaths() {
    }

    /**
     * For a servlet mapped at {@code <path>/*}: the one path segment after {@code <path>},
     * or empty if there is none or there are more.
     */
    static Optional<String> connectionId(HttpServletRequest req) {
        var pathInfo = req.getPathInfo();
        if (pathInfo == null || pathInfo.length() < 2 || pathInfo.indexOf('/', 1) >= 0) {
            return Optional.empty();
        }
        return Optional.of(pathInfo.substring(1));
    }
}
