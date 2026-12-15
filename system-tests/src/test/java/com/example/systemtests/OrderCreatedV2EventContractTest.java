package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * For each confirmed order, Orders publishes exactly one order.created.v1 (unchanged) and one order.created.v2, on
 * orders.events with exactly those routing keys. Observed through two exclusive test queues, one per routing key;
 * the Notifications queues are never read.
 */
@Tag("smoke")
class OrderCreatedV2EventContractTest {

    private static final String EXCHANGE = "orders.events";

    private Connection connection;
    private Channel channel;
    private final Map<String, String> queues = new java.util.HashMap<>();
    private final Map<String, List<GetResponse>> received = new java.util.HashMap<>();

    @BeforeEach
    void bindTestQueues() throws Exception {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Env.RABBIT_HOST);
        f.setPort(Env.RABBIT_PORT);
        f.setVirtualHost(Env.RABBIT_VHOST);
        f.setUsername(Env.RABBIT_USER);
        f.setPassword(Env.RABBIT_PASSWORD);
        connection = f.newConnection("system-tests-order-created-v1-v2");
        channel = connection.createChannel();
        for (String key : List.of("order.created.v1", "order.created.v2")) {
            String q = "smoke." + key + "." + UUID.randomUUID();
            channel.queueDeclare(q, false, true, true, Map.of());
            channel.queueBind(q, EXCHANGE, key);
            queues.put(key, q);
            received.put(key, new ArrayList<>());
        }
    }

    @AfterEach
    void close() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    @DisplayName("checked-in v2 example is valid against the v2 schema, and not against v1")
    void exampleMatchesSchema() throws IOException {
        JsonNode example = Api.JSON.readTree(Env.CONTRACTS_DIR.resolve("events/order-created.v2.example.json").toFile());
        assertThat(validate("order-created.v2.schema.json", example)).isEmpty();
        assertThat(validate("order-created.v1.schema.json", example)).isNotEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"STANDARD", "EXPRESS"})
    @DisplayName("one v1 (unchanged) and one v2 per confirmed order, same order, distinct event IDs, documented AMQP metadata")
    void confirmedCheckoutPublishesV1AndV2(String option) {
        Compose.loadDemoData();
        Api.Contact contact = Api.Contact.unique();
        Api.Response created = Api.checkout(Map.of("KB-001", 2, "MS-002", 1), contact, option);
        assertThat(created.status()).as("checkout, body=%s", created.raw()).isEqualTo(201);
        String orderId = created.body().get("orderId").asText();

        // A later order is the sentinel: its events leave the outbox after this order's, so once they are in,
        // a duplicate of this order's events would be in too.
        Api.Response sentinel = Api.createOrder(Map.of("LS-006", 1));
        assertThat(sentinel.status()).isEqualTo(201);
        String sentinelId = sentinel.body().get("orderId").asText();
        awaitFor(sentinelId);

        List<GetResponse> v1s = eventsFor("order.created.v1", orderId);
        List<GetResponse> v2s = eventsFor("order.created.v2", orderId);
        assertThat(v1s).as("order.created.v1 events of the order").hasSize(1);
        assertThat(v2s).as("order.created.v2 events of the order").hasSize(1);
        JsonNode v1 = json(v1s.get(0));
        JsonNode v2 = json(v2s.get(0));

        // v1: exactly as before.
        assertThat(validate("order-created.v1.schema.json", v1)).as("v1 schema violations of %s", v1).isEmpty();
        assertThat(v1.at("/data/deliveryOption").isMissingNode()).isTrue();
        assertAmqp(v1s.get(0), "order.created.v1", 1, v1);
        // v2: the v1 content plus the chosen delivery option.
        assertThat(validate("order-created.v2.schema.json", v2)).as("v2 schema violations of %s", v2).isEmpty();
        assertThat(v2.get("eventVersion").asInt()).isEqualTo(2);
        assertThat(v2.at("/data/deliveryOption").asText()).isEqualTo(option);
        assertAmqp(v2s.get(0), "order.created.v2", 2, v2);

        // Same order, same facts, different logical events.
        assertThat(v2.get("eventId").asText()).isNotEqualTo(v1.get("eventId").asText());
        for (String pointer : List.of("/data/orderId", "/data/status", "/data/createdAt", "/data/items", "/occurredAt",
                "/producer", "/eventType")) {
            assertThat(v2.at(pointer)).as(pointer).isEqualTo(v1.at(pointer));
        }
        assertThat(v1.at("/data/orderId").asText()).isEqualTo(orderId);
        // No contact or address data in either version.
        for (JsonNode e : List.of(v1, v2)) {
            assertThat(e.toString()).doesNotContain(contact.email(), contact.name(), contact.line1(), contact.postalCode(),
                    contact.city());
        }
        Api.awaitNotification(UUID.fromString(orderId));
    }

    @Test
    @DisplayName("rejected orders publish neither version")
    void rejectedOrderPublishesNothing() {
        Compose.loadDemoData();
        int tooMany = Api.stock().get("CB-005").available() + 1;
        Api.Response rejected = Api.checkout(Map.of("CB-005", tooMany), Api.Contact.unique(), "EXPRESS");
        assertThat(rejected.status()).isEqualTo(409);
        String rejectedId = rejected.body().get("orderId").asText();

        Api.Response sentinel = Api.createOrder(Map.of("LS-006", 1));
        awaitFor(sentinel.body().get("orderId").asText());

        assertThat(eventsFor("order.created.v1", rejectedId)).isEmpty();
        assertThat(eventsFor("order.created.v2", rejectedId)).isEmpty();
    }

    private static void assertAmqp(GetResponse d, String routingKey, int version, JsonNode payload) {
        assertThat(d.getEnvelope().getExchange()).isEqualTo(EXCHANGE);
        assertThat(d.getEnvelope().getRoutingKey()).as("routing key").isEqualTo(routingKey);
        var props = d.getProps();
        assertThat(props.getContentType()).as("content_type").isEqualTo("application/json");
        assertThat(props.getMessageId()).as("message_id = eventId").isEqualTo(payload.get("eventId").asText());
        assertThat(props.getType()).as("AMQP type").isEqualTo(routingKey);
        assertThat(String.valueOf(props.getHeaders().get("event-type"))).isEqualTo("order.created");
        Object eventVersion = props.getHeaders().get("event-version");
        assertThat(eventVersion).as("event-version header is a number").isInstanceOf(Number.class);
        assertThat(((Number) eventVersion).intValue()).isEqualTo(version);
        assertThat(props.getDeliveryMode()).as("persistent").isEqualTo(2);
    }

    private void awaitFor(String sentinelOrderId) {
        Await.until("v1 and v2 of sentinel order " + sentinelOrderId, () ->
                !eventsFor("order.created.v1", sentinelOrderId).isEmpty()
                        && !eventsFor("order.created.v2", sentinelOrderId).isEmpty() ? true : null);
    }

    private List<GetResponse> eventsFor(String routingKey, String orderId) {
        try {
            GetResponse r;
            while ((r = channel.basicGet(queues.get(routingKey), true)) != null) {
                received.get(routingKey).add(r);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return received.get(routingKey).stream()
                .filter(d -> orderId.equals(json(d).at("/data/orderId").asText()))
                .toList();
    }

    private static JsonNode json(GetResponse d) {
        try {
            return Api.JSON.readTree(d.getBody());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Set<String> validate(String schemaFile, JsonNode payload) {
        try {
            JsonNode schemaNode = Api.JSON.readTree(Files.readString(Env.CONTRACTS_DIR.resolve("events/" + schemaFile)));
            SchemaValidatorsConfig config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
            JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaNode, config);
            return schema.validate(payload).stream().map(ValidationMessage::getMessage).collect(Collectors.toSet());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
