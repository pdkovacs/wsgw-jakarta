package io.github.pdkovacs.wsgw.e2e.app.conntrack;

import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Keeps one item per connection in the Go app's table: partition key {@code UserId}, sort
 * key {@code ConnectionId}. The table is the deployment's to create. Credentials come from
 * the SDK's default chain.
 */
public class DynamodbConnectionTracker implements WsConnections {

    private static final String TABLE_NAME = "WsgwConnectionIds";
    private static final String USER_ID = "UserId";
    private static final String CONNECTION_ID = "ConnectionId";
    private static final String DATE_CREATED = "DateCreated";
    private static final Region REGION = Region.EU_WEST_2;
    // As in the Go app. The SDK's default of 50 would be an unintended cap on concurrent callers.
    private static final int MAX_HTTP_CONNECTIONS = 512;

    private final DynamoDbClient client;

    private DynamodbConnectionTracker(DynamoDbClient client) {
        this.client = client;
    }

    /**
     * @param endpoint overrides the region's AWS endpoint, e.g. for dynamodb-local
     */
    public static DynamodbConnectionTracker create(Optional<URI> endpoint) {
        var builder = DynamoDbClient.builder()
                .region(REGION)
                .httpClientBuilder(Apache5HttpClient.builder().maxConnections(MAX_HTTP_CONNECTIONS));
        endpoint.ifPresent(builder::endpointOverride);
        return new DynamodbConnectionTracker(builder.build());
    }

    @Override
    public void addConnection(String userId, String connId) {
        client.putItem(request -> request
                .tableName(TABLE_NAME)
                .item(Map.of(
                        USER_ID, string(userId),
                        CONNECTION_ID, string(connId),
                        DATE_CREATED, string(Instant.now().toString()))));
    }

    @Override
    public boolean removeConnection(String userId, String connId) {
        var response = client.deleteItem(request -> request
                .tableName(TABLE_NAME)
                .key(Map.of(USER_ID, string(userId), CONNECTION_ID, string(connId)))
                .returnValues(ReturnValue.ALL_OLD));
        return response.hasAttributes();
    }

    @Override
    public List<String> getConnections(String userId) {
        var pages = client.queryPaginator(request -> request
                .tableName(TABLE_NAME)
                .keyConditionExpression("#userId = :userId")
                .expressionAttributeNames(Map.of("#userId", USER_ID))
                .expressionAttributeValues(Map.of(":userId", string(userId))));
        return pages.items().stream()
                .map(item -> item.get(CONNECTION_ID).s())
                .toList();
    }

    @Override
    public void close() {
        client.close();
    }

    private static AttributeValue string(String value) {
        return AttributeValue.fromS(value);
    }
}
