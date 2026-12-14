package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verifies the order.cancelled.v1 payload actually published to RabbitMQ against
 * contracts/events/order-cancelled.v1.schema.json, using its own exclusive, auto-delete queue bound to
 * orders.events / order.cancelled.v1 (never consuming from notifications.order-cancelled.v1).
 */
@Tag("smoke")
class OrderCancelledEventContractTest {

    private static final String EXCHANGE = "orders.events";
    private static final String ROUTING_KEY = "order.cancelled.v1";

    private Connection connection;
    private Channel channel;
    private String queue;
    private final List<GetResponse> received = new ArrayList<>();

    @BeforeEach
    void bindTestQueue() throws Exception {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Env.RABBIT_HOST);
        f.setPort(Env.RABBIT_PORT);
        f.setVirtualHost(Env.RABBIT_VHOST);
        f.setUsername(Env.RABBIT_USER);
        f.setPassword(Env.RABBIT_PASSWORD);
        connection = f.newConnection("system-tests-cancel-contract-check");
        channel = connection.createChannel();
        queue = "smoke.order-cancelled." + UUID.randomUUID();
        channel.queueDeclare(queue, false, true, true, Map.of());
        channel.queueBind(queue, EXCHANGE, ROUTING_KEY);
    }

    @AfterEach
    void close() throws Exception {
        if (connection != null) {
            connection.close(); // exclusive queue is deleted with the connection
        }
    }

    @Test
    @DisplayName("checked-in order.cancelled.v1 example payload is valid against the schema")
    void exampleMatchesSchema() throws IOException {
        JsonNode example = Api.JSON.readTree(Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.example.json").toFile());
        assertThat(validate(example)).as("schema violations of the example payload").isEmpty();
    }

    @Test
    @DisplayName("published order.cancelled.v1: schema, AMQP properties, released quantities, exactly one event")
    void publishedEventMatchesSchemaAndIsPublishedOnce() throws Exception {
        Compose.loadDemoData();
        Api.Response created = Api.createOrder(Map.of("KB-001", 2, "LS-006", 1));
        assertThat(created.status()).as("POST /api/orders, body=%s", created.raw()).isEqualTo(201);
        String orderId = created.body().get("orderId").asText();

        Api.Response cancelled = Api.cancelOrder(UUID.fromString(orderId));
        assertThat(cancelled.status()).as("cancel, body=%s", cancelled.raw()).isEqualTo(200);

        GetResponse delivery = Await.until("order.cancelled.v1 for order " + orderId + " on test queue " + queue,
                () -> eventsFor(orderId).isEmpty() ? null : eventsFor(orderId).get(0));

        String raw = new String(delivery.getBody(), StandardCharsets.UTF_8);
        JsonNode payload = Api.JSON.readTree(raw);
        assertThat(validate(payload)).as("schema violations of published payload %s", raw).isEmpty();

        assertThat(delivery.getEnvelope().getExchange()).as("exchange").isEqualTo(EXCHANGE);
        assertThat(delivery.getEnvelope().getRoutingKey()).as("routing key").isEqualTo(ROUTING_KEY);
        var props = delivery.getProps();
        assertThat(props.getContentType()).as("content_type").isEqualTo("application/json");
        assertThat(props.getType()).as("AMQP type property").isEqualTo("order.cancelled.v1");
        assertThat(props.getMessageId()).as("message_id = eventId").isEqualTo(payload.get("eventId").asText());

        assertThat(payload.get("eventType").asText()).isEqualTo("order.cancelled");
        assertThat(payload.path("data").path("status").asText()).isEqualTo("CANCELLED");
        Map<String, Integer> items = new HashMap<>();
        payload.path("data").path("items").forEach(i -> items.put(i.get("sku").asText(), i.get("quantity").asInt()));
        assertThat(items).as("released quantities").isEqualTo(Map.of("KB-001", 2, "LS-006", 1));
        OffsetDateTime occurredAt = OffsetDateTime.parse(payload.get("occurredAt").asText());
        assertThat(occurredAt.toInstant()).as("occurredAt = cancellation time")
                .isEqualTo(java.time.Instant.parse(cancelled.body().get("updatedAt").asText()));

        // A repeated cancellation publishes nothing. Sentinel: a later cancellation's event arrives after it.
        assertThat(Api.cancelOrder(UUID.fromString(orderId)).status()).isEqualTo(200);
        Api.Response sentinel = Api.createOrder(Map.of("MS-002", 1));
        String sentinelId = sentinel.body().get("orderId").asText();
        assertThat(Api.cancelOrder(UUID.fromString(sentinelId)).status()).isEqualTo(200);
        Await.until("order.cancelled.v1 for sentinel order " + sentinelId,
                () -> eventsFor(sentinelId).isEmpty() ? null : Boolean.TRUE);
        Await.sleep(Duration.ofMillis(500));
        assertThat(eventsFor(orderId)).as("order.cancelled.v1 events for order %s", orderId).hasSize(1);

        // The test queue is a copy: Notifications still receives and processes the event.
        Api.awaitCancellationNotification(UUID.fromString(orderId));
    }

    /** Drains the test queue into {@link #received} and returns the events seen so far for one order. */
    private List<GetResponse> eventsFor(String orderId) {
        try {
            GetResponse r;
            while ((r = channel.basicGet(queue, true)) != null) {
                received.add(r);
            }
            List<GetResponse> result = new ArrayList<>();
            for (GetResponse g : received) {
                if (orderId.equals(Api.JSON.readTree(g.getBody()).path("data").path("orderId").asText())) {
                    result.add(g);
                }
            }
            return result;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Set<String> validate(JsonNode payload) throws IOException {
        JsonNode schemaNode = Api.JSON.readTree(
                Files.readString(Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.schema.json")));
        SchemaValidatorsConfig config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaNode, config);
        return schema.validate(payload).stream().map(ValidationMessage::getMessage).collect(Collectors.toSet());
    }
}
