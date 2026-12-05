package io.github.pdkovacs.wsgw.e2e.app.conntrack;

import java.util.List;

public interface WsConnections extends AutoCloseable {
    void addConnection(String userId, String connId);

    boolean removeConnection(String userId, String connId);

    List<String> getConnections(String userId);

    // Releases the backend's client, if there is one
    @Override
    default void close() {
    }
}
