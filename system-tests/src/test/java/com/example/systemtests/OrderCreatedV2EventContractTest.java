package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 * Both confirmations actually published for a confirmed order: one order.created.v1 (unchanged) and one
 * order.created.v2 (with deliveryOption), observed on separate exclusive test queues bound to orders.events.
 */
@Tag("smoke")
class OrderCreatedV2EventContractTest {

    record Delivery(JsonNode body, String raw, GetResponse amqp) {
    }

    private Connection connection;
    private Channel channel;
    private final Map<String, String> queues = new java.util.HashMap<>();
    private final Map<String, List<Delivery>> received = Map.of("order.created.v1", new ArrayList<>(),
            "order.created.v2", new ArrayList<>());

    @BeforeEach
    void bindTestQueues() throws Exception {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Env.RABBIT_HOST);
        f.setPort(Env.RABBIT_PORT);
        f.setVirtualHost(Env.RABBIT_VHOST);
        f.setUsername(Env.RABBIT_USER);
        f.setPassword(Env.RABBIT_PASSWORD);
        connection = f.newConnection("system-tests-order-created-v2-contract");
        channel = connection.createChannel();
        for (String key : received.keySet()) {
            String queue = "smoke." + key.replace('.', '-') + "." + UUID.randomUUID();
            channel.queueDeclare(queue, false, true, true, Map.of());
            channel.queueBind(queue, "orders.events", key);
            queues.put(key, queue);
        }
    }

    @AfterEach
    void close() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    @DisplayName("checked-in v2 example is valid; the v1 example is still valid v1")
    void examplesMatchSchemas() throws IOException {
        assertThat(validate("order-created.v2.schema.json", read("order-created.v2.example.json"))).isEmpty();
        assertThat(validate("order-created.v1.schema.json", read("order-created.v1.example.json"))).isEmpty();
    }

    @Test
    @DisplayName("a confirmed checkout publishes exactly one v1 and one v2 for the same order, both conforming")
    void confirmedOrderPublishesV1AndV2() throws Exception {
        Compose.loadDemoData();
        Api.Contact contact = Api.Contact.unique();
        Api.Response created = Api.checkout(Map.of("KB-001", 1, "MS-002", 2), contact, "EXPRESS");
        assertThat(created.status()).as("checkout, body=%s", created.raw()).isEqualTo(201);
        String orderId = created.body().get("orderId").asText();

        Delivery v1 = await("order.created.v1", orderId);
        Delivery v2 = await("order.created.v2", orderId);

        // v1: unchanged schema, body and AMQP metadata.
        assertThat(validate("order-created.v1.schema.json", v1.body())).as("v1 violations of %s", v1.raw()).isEmpty();
        assertThat(v1.body().get("eventVersion").asInt()).isEqualTo(1);
        assertThat(v1.body().get("data").has("deliveryOption")).as("v1 has no deliveryOption").isFalse();
        assertProperties(v1, "order.created.v1", 1);

        // v2: closed v2 schema, deliveryOption, AMQP metadata.
        assertThat(validate("order-created.v2.schema.json", v2.body())).as("v2 violations of %s", v2.raw()).isEmpty();
        assertThat(v2.body().get("eventVersion").asInt()).isEqualTo(2);
        assertThat(v2.body().at("/data/deliveryOption").asText()).isEqualTo("EXPRESS");
        assertProperties(v2, "order.created.v2", 2);
        assertThat(v2.amqp().getProps().getHeaders().get("event-version")).as("event-version header is the number 2")
                .isInstanceOf(Number.class);

        // Same confirmation, distinct logical events.
        assertThat(v2.body().get("eventId").asText()).isNotEqualTo(v1.body().get("eventId").asText());
        ObjectNode v2Data = (ObjectNode) v2.body().get("data").deepCopy();
        v2Data.remove("deliveryOption");
        assertThat(v2Data).as("v2 data = v1 data + deliveryOption").isEqualTo(v1.body().get("data"));
        assertThat(v2.body().get("occurredAt")).isEqualTo(v1.body().get("occurredAt"));
        for (Delivery d : List.of(v1, v2)) {
            assertThat(d.raw()).as("no contact or address data")
                    .doesNotContain(contact.email(), contact.name(), contact.line1(), contact.postalCode(), contact.city());
        }

        // Exactly one of each: a later order's events arrive after any duplicate of this one.
        Api.Response sentinel = Api.createOrder(Map.of("MS-002", 1));
        String sentinelId = sentinel.body().get("orderId").asText();
        Delivery sentinelV2 = await("order.created.v2", sentinelId);
        await("order.created.v1", sentinelId);
        assertThat(sentinelV2.body().at("/data/deliveryOption").asText()).as("legacy order in v2").isEqualTo("STANDARD");
        assertThat(eventsFor("order.created.v1", orderId)).hasSize(1);
        assertThat(eventsFor("order.created.v2", orderId)).hasSize(1);
        DeliveryOptionSmokeTest.assertEnrichedConfirmation(UUID.fromString(orderId), "EXPRESS");
    }

    private void assertProperties(Delivery d, String routingKey, int version) {
        assertThat(d.amqp().getEnvelope().getExchange()).isEqualTo("orders.events");
        assertThat(d.amqp().getEnvelope().getRoutingKey()).isEqualTo(routingKey);
        var props = d.amqp().getProps();
        assertThat(props.getContentType()).isEqualTo("application/json");
        assertThat(props.getType()).isEqualTo(routingKey);
        assertThat(props.getMessageId()).as("message_id = eventId").isEqualTo(d.body().get("eventId").asText());
        assertThat(String.valueOf(props.getHeaders().get("event-type"))).isEqualTo("order.created");
        assertThat(((Number) props.getHeaders().get("event-version")).intValue()).isEqualTo(version);
    }

    private Delivery await(String routingKey, String orderId) {
        return Await.until(routingKey + " for order " + orderId, () -> {
            List<Delivery> events = eventsFor(routingKey, orderId);
            return events.isEmpty() ? null : events.get(0);
        });
    }

    private List<Delivery> eventsFor(String routingKey, String orderId) {
        try {
            GetResponse r;
            while ((r = channel.basicGet(queues.get(routingKey), true)) != null) {
                String raw = new String(r.getBody(), StandardCharsets.UTF_8);
                received.get(routingKey).add(new Delivery(Api.JSON.readTree(raw), raw, r));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return received.get(routingKey).stream()
                .filter(d -> orderId.equals(d.body().at("/data/orderId").asText())).toList();
    }

    private static JsonNode read(String file) throws IOException {
        return Api.JSON.readTree(Env.CONTRACTS_DIR.resolve("events/" + file).toFile());
    }

    private static Set<String> validate(String schemaFile, JsonNode payload) throws IOException {
        JsonNode schema = Api.JSON.readTree(Files.readString(Env.CONTRACTS_DIR.resolve("events/" + schemaFile)));
        return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(schema, SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build())
                .validate(payload).stream().map(ValidationMessage::getMessage).collect(Collectors.toSet());
    }
}
