package io.github.pdkovacs.wsgw.e2e.app.conntrack;

import io.github.pdkovacs.wsgw.e2e.app.Config;

import java.net.URI;

public final class WsConnectionsFactory {

    private WsConnectionsFactory() {
    }

    public static WsConnections wsConnections(Config config) {
        Config.ConnectionTracking tracking = config.getConnectionTracking();
        return switch (tracking) {
            case IN_MEMORY -> new InMemoryConnectionTracker();
            case DYNAMODB -> DynamodbConnectionTracker.create(config.getConnectionTrackingUrl().map(URI::create));
            // Config guarantees the URL for valkey
            case VALKEY -> ValkeyConnectionTracker.create(URI.create(config.getConnectionTrackingUrl().orElseThrow()));
        };
    }
}
