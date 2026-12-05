package io.github.pdkovacs.wsgw.e2e.app.conntrack;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;

import java.net.URI;
import java.util.List;

/**
 * Keeps one set of connectionIds per user, under the Go app's keys. All callers share
 * one TCP connection, on which Lettuce pipelines concurrent commands.
 */
public class ValkeyConnectionTracker implements WsConnections {

    private static final String KEY_PREFIX = "wsgw:conntrack:";
    private static final int DEFAULT_PORT = 6379;

    private final RedisClient client;
    private final StatefulRedisConnection<String, String> connection;

    private ValkeyConnectionTracker(RedisClient client, StatefulRedisConnection<String, String> connection) {
        this.client = client;
        this.connection = connection;
    }

    /**
     * Connects eagerly, so an unreachable server fails the app's start.
     *
     * @param url only its host and port are used
     */
    public static ValkeyConnectionTracker create(URI url) {
        if (url.getHost() == null) {
            throw new IllegalArgumentException("Valkey URL without a host: " + url);
        }
        int port = url.getPort() == -1 ? DEFAULT_PORT : url.getPort();
        var client = RedisClient.create(RedisURI.create(url.getHost(), port));
        try {
            return new ValkeyConnectionTracker(client, client.connect());
        } catch (RuntimeException e) {
            client.shutdown();
            throw e;
        }
    }

    @Override
    public void addConnection(String userId, String connId) {
        connection.sync().sadd(key(userId), connId);
    }

    @Override
    public boolean removeConnection(String userId, String connId) {
        return connection.sync().srem(key(userId), connId) > 0;
    }

    @Override
    public List<String> getConnections(String userId) {
        return List.copyOf(connection.sync().smembers(key(userId)));
    }

    @Override
    public void close() {
        connection.close();
        client.shutdown();
    }

    private static String key(String userId) {
        return KEY_PREFIX + userId;
    }
}
