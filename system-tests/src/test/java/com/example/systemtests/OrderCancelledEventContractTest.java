package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.util.ArrayList;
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
 * contracts/events/order-cancelled.v1.schema.json. Uses its own exclusive, auto-delete queue bound to the same
 * exchange and routing key, so it never consumes messages from notifications.order-cancelled.v1.
 */
@Tag("smoke")
class OrderCancelledEventContractTest {

    private static final String EXCHANGE = "orders.events";
    private static final String ROUTING_KEY = "order.cancelled.v1";

    private Connection connection;
    private Channel channel;
    private String queue;

    @BeforeEach
    void bindTestQueue() throws Exception {
        connection = factory(Env.RABBIT_USER, Env.RABBIT_PASSWORD).newConnection("system-tests-cancel-contract-check");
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
    @DisplayName("checked-in order.cancelled example payload is valid against the v1 schema")
    void exampleMatchesSchema() throws IOException {
        JsonNode example = Api.JSON.readTree(Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.example.json").toFile());
        assertThat(validate(example)).as("schema violations of the example payload").isEmpty();
    }

    @Test
    @DisplayName("published order.cancelled.v1 payload and AMQP properties match the contract; one event per order")
    void publishedEventMatchesSchema() throws Exception {
        Compose.loadDemoData();
        UUID orderId = Api.confirmedOrder(Map.of("KB-001", 2, "MS-002", 1));
        Api.Response cancelled = Api.cancel(orderId);
        assertThat(cancelled.status()).as("cancel, body=%s", cancelled.raw()).isEqualTo(200);

        GetResponse delivery = awaitEventFor(orderId.toString());
        String raw = new String(delivery.getBody(), StandardCharsets.UTF_8);
        JsonNode payload = Api.JSON.readTree(raw);
        assertThat(validate(payload)).as("schema violations of published payload %s", raw).isEmpty();

        assertThat(delivery.getEnvelope().getExchange()).as("exchange").isEqualTo(EXCHANGE);
        assertThat(delivery.getEnvelope().getRoutingKey()).as("routing key").isEqualTo(ROUTING_KEY);
        var props = delivery.getProps();
        assertThat(props.getContentType()).as("content_type").isEqualTo("application/json");
        assertThat(props.getType()).as("AMQP type property").isEqualTo("order.cancelled.v1");
        assertThat(props.getMessageId()).as("message_id = eventId").isEqualTo(payload.get("eventId").asText());
        assertThat(String.valueOf(props.getHeaders().get("event-type"))).as("event-type header").isEqualTo("order.cancelled");
        assertThat(String.valueOf(props.getHeaders().get("event-version"))).as("event-version header").isEqualTo("1");
        assertThat(props.getDeliveryMode()).as("persistent delivery mode").isEqualTo(2);

        assertThat(payload.at("/data/orderId").asText()).isEqualTo(orderId.toString());
        assertThat(payload.at("/data/status").asText()).isEqualTo("CANCELLED");
        assertThat(OrderCancellationSmokeTest.quantities(payload.at("/data/items")))
                .as("released quantities").isEqualTo(Map.of("KB-001", 2, "MS-002", 1));
        OffsetDateTime occurredAt = OffsetDateTime.parse(payload.get("occurredAt").asText());
        assertThat(occurredAt.toInstant()).as("occurredAt = cancellation time = order updatedAt")
                .isEqualTo(OffsetDateTime.parse(cancelled.body().get("updatedAt").asText()).toInstant());

        // Repeating the request publishes nothing new. A later cancellation is the sentinel on the same path.
        assertThat(Api.cancel(orderId).status()).isEqualTo(200);
        UUID sentinel = Api.confirmedOrder(Map.of("LS-006", 1));
        assertThat(Api.cancel(sentinel).status()).isEqualTo(200);
        List<JsonNode> seen = drainUntil(sentinel.toString());
        assertThat(seen).as("further order.cancelled events for order %s", orderId)
                .noneMatch(e -> orderId.toString().equals(e.at("/data/orderId").asText()));
    }

    @Test
    @DisplayName("a re-delivered order.cancelled.v1 (same eventId) does not create another notification")
    void redeliveryCreatesNoSecondNotification() throws Exception {
        Compose.loadDemoData();
        UUID orderId = Api.confirmedOrder(Map.of("HP-008", 1));
        assertThat(Api.cancel(orderId).status()).isEqualTo(200);
        GetResponse original = awaitEventFor(orderId.toString());
        JsonNode notification = Api.awaitCancellationNotification(orderId);

        // Re-publish the captured message byte-for-byte, with the same properties (same message_id / eventId),
        // as the broker would on a re-delivery. The smoke observer may not write to orders.events, so the
        // local development admin publishes it.
        try (Connection admin = factory(Env.RABBIT_ADMIN_USER, Env.RABBIT_ADMIN_PASSWORD).newConnection("system-tests-redelivery");
             Channel ch = admin.createChannel()) {
            ch.confirmSelect();
            ch.basicPublish(EXCHANGE, ROUTING_KEY, original.getProps(), original.getBody());
            ch.waitForConfirmsOrDie(5_000);
        }

        UUID sentinel = Api.confirmedOrder(Map.of("LS-006", 1));
        assertThat(Api.cancel(sentinel).status()).isEqualTo(200);
        Api.awaitCancellationNotification(sentinel); // same queue and consumer: the duplicate was processed before it

        assertThat(Api.notificationsFor(orderId, "ORDER_CANCELLED")).as("cancellation notifications after re-delivery")
                .containsExactly(notification);
    }

    private static ConnectionFactory factory(String user, String password) {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Env.RABBIT_HOST);
        f.setPort(Env.RABBIT_PORT);
        f.setVirtualHost(Env.RABBIT_VHOST);
        f.setUsername(user);
        f.setPassword(password);
        return f;
    }

    private GetResponse awaitEventFor(String orderId) {
        return Await.until("order.cancelled.v1 for order " + orderId + " on test queue " + queue, () -> {
            try {
                GetResponse r;
                while ((r = channel.basicGet(queue, true)) != null) {
                    if (orderId.equals(Api.JSON.readTree(r.getBody()).at("/data/orderId").asText())) {
                        return r;
                    }
                }
                return null;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** Collects every event on the test queue up to and including the one for {@code orderId}. */
    private List<JsonNode> drainUntil(String orderId) {
        List<JsonNode> seen = new ArrayList<>();
        Await.until("order.cancelled.v1 for sentinel order " + orderId, () -> {
            try {
                GetResponse r;
                while ((r = channel.basicGet(queue, true)) != null) {
                    JsonNode event = Api.JSON.readTree(r.getBody());
                    if (orderId.equals(event.at("/data/orderId").asText())) {
                        return event;
                    }
                    seen.add(event);
                }
                return null;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        return seen;
    }

    private static Set<String> validate(JsonNode payload) throws IOException {
        JsonNode schemaNode = Api.JSON.readTree(
                Files.readString(Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.schema.json")));
        SchemaValidatorsConfig config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaNode, config);
        return schema.validate(payload).stream().map(ValidationMessage::getMessage).collect(Collectors.toSet());
    }
}
