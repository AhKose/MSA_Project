package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
 * Verifies the v1 payload actually published to RabbitMQ against contracts/events/order-created.v1.schema.json.
 * Uses its own exclusive, auto-delete queue bound to the same exchange and routing key, so it never consumes
 * messages from notifications.order-created.v1.
 */
@Tag("smoke")
class OrderCreatedEventContractTest {

    private static final String EXCHANGE = "orders.events";
    private static final String ROUTING_KEY = "order.created.v1";

    private Connection connection;
    private Channel channel;
    private String queue;

    @BeforeEach
    void bindTestQueue() throws Exception {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Env.RABBIT_HOST);
        f.setPort(Env.RABBIT_PORT);
        f.setVirtualHost(Env.RABBIT_VHOST);
        f.setUsername(Env.RABBIT_USER);
        f.setPassword(Env.RABBIT_PASSWORD);
        connection = f.newConnection("system-tests-contract-check");
        channel = connection.createChannel();
        queue = "smoke.order-created." + UUID.randomUUID();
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
    @DisplayName("checked-in example payload is valid against the v1 schema")
    void exampleMatchesSchema() throws IOException {
        JsonNode example = Api.JSON.readTree(Env.CONTRACTS_DIR.resolve("events/order-created.v1.example.json").toFile());
        assertThat(validate(example)).as("schema violations of the example payload").isEmpty();
    }

    @Test
    @DisplayName("published order.created.v1 payload and AMQP properties match the contract")
    void publishedEventMatchesSchema() throws Exception {
        Compose.loadDemoData();
        Api.Response created = Api.createOrder(Map.of("MS-002", 1));
        assertThat(created.status()).as("POST /api/orders, body=%s", created.raw()).isEqualTo(201);
        String orderId = created.body().get("orderId").asText();

        GetResponse delivery = Await.until("order.created.v1 for order " + orderId + " on test queue " + queue, () -> {
            try {
                GetResponse r;
                while ((r = channel.basicGet(queue, true)) != null) {
                    JsonNode body = Api.JSON.readTree(r.getBody());
                    if (orderId.equals(body.path("data").path("orderId").asText())) {
                        return r;
                    }
                }
                return null;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });

        String raw = new String(delivery.getBody(), StandardCharsets.UTF_8);
        JsonNode payload = Api.JSON.readTree(raw);
        assertThat(validate(payload)).as("schema violations of published payload %s", raw).isEmpty();

        assertThat(delivery.getEnvelope().getExchange()).as("exchange").isEqualTo(EXCHANGE);
        assertThat(delivery.getEnvelope().getRoutingKey()).as("routing key").isEqualTo(ROUTING_KEY);
        var props = delivery.getProps();
        assertThat(props.getContentType()).as("content_type").isEqualTo("application/json");
        assertThat(props.getType()).as("AMQP type property").isEqualTo("order.created.v1");
        assertThat(props.getMessageId()).as("message_id = eventId").isEqualTo(payload.get("eventId").asText());
        assertThat(String.valueOf(props.getHeaders().get("event-type"))).as("event-type header").isEqualTo("order.created");
        assertThat(String.valueOf(props.getHeaders().get("event-version"))).as("event-version header").isEqualTo("1");
        assertThat(props.getDeliveryMode()).as("persistent delivery mode").isEqualTo(2);

        assertThat(payload.path("data").path("items").get(0).path("sku").asText()).isEqualTo("MS-002");
        assertThat(payload.path("data").path("items").get(0).path("quantity").asInt()).isEqualTo(1);

        // The test queue is a copy: the Notifications service still receives and processes the event.
        Api.awaitNotification(UUID.fromString(orderId));
    }

    @Test
    @DisplayName("checkout publishes the unchanged v1 event without contact or delivery details")
    void checkoutEventCarriesNoContactDetails() throws Exception {
        Compose.loadDemoData();
        Api.Contact contact = Api.Contact.unique();
        Api.Response created = Api.checkout(Map.of("DL-007", 1), contact);
        assertThat(created.status()).as("POST /api/checkout, body=%s", created.raw()).isEqualTo(201);
        String orderId = created.body().get("orderId").asText();

        GetResponse delivery = awaitEventFor(orderId);
        String raw = new String(delivery.getBody(), StandardCharsets.UTF_8);
        assertThat(validate(Api.JSON.readTree(raw))).as("schema violations of %s", raw).isEmpty();
        assertThat(raw).as("order.created.v1 payload must not carry checkout details")
                .doesNotContain(contact.email(), contact.name(), contact.line1(), contact.postalCode(), contact.city());
        Api.awaitNotification(UUID.fromString(orderId));
    }

    @Test
    void bothPublishedVersionsShareTheOrderAndV2CarriesTheSelectedOption() throws Exception {
        Compose.loadDemoData();
        String v2Queue = queue + ".v2";
        channel.queueDeclare(v2Queue, false, true, true, Map.of());
        channel.queueBind(v2Queue, EXCHANGE, "order.created.v2");
        var v2Schema = schema("order-created.v2.schema.json");
        assertThat(v2Schema.validate(Api.JSON.readTree(
                Env.CONTRACTS_DIR.resolve("events/order-created.v2.example.json").toFile()))).isEmpty();

        for (String option : List.of("STANDARD", "EXPRESS")) {
            var checkout = Api.checkoutBody(Map.of("KB-001", 1), Api.Contact.unique());
            checkout.put("deliveryOption", option);
            Api.Response created = Api.post("/api/checkout", checkout);
            assertThat(created.status()).as("checkout with %s, response=%s", option, created.raw()).isEqualTo(201);
            String orderId = created.body().get("orderId").asText();
            assertThat(Api.get("/api/orders/" + orderId).body().path("deliveryOption").asText()).isEqualTo(option);
            GetResponse v1 = awaitEventFor(orderId);
            GetResponse v2 = awaitEventFor(orderId, v2Queue);
            JsonNode v1Payload = Api.JSON.readTree(v1.getBody());
            JsonNode v2Payload = Api.JSON.readTree(v2.getBody());
            assertThat(validate(v1Payload)).isEmpty();
            assertThat(v2Schema.validate(v2Payload)).isEmpty();
            String v2Id = v2Payload.get("eventId").asText();
            assertThat(v2Id).isNotEqualTo(v1Payload.get("eventId").asText());
            assertThat(v2Payload.get("occurredAt")).isEqualTo(v1Payload.get("occurredAt"));
            var data = (com.fasterxml.jackson.databind.node.ObjectNode) v2Payload.get("data");
            assertThat(data.remove("deliveryOption").asText()).isEqualTo(option);
            assertThat(data).isEqualTo(v1Payload.get("data"));
            assertThat(v2.getEnvelope().getExchange()).isEqualTo(EXCHANGE);
            assertThat(v2.getEnvelope().getRoutingKey()).isEqualTo("order.created.v2");
            assertThat(v2.getProps().getContentType()).isEqualTo("application/json");
            assertThat(v2.getProps().getMessageId()).isEqualTo(v2Id);
            assertThat(v2.getProps().getType()).isEqualTo("order.created.v2");
            assertThat(v2.getProps().getHeaders().get("event-type").toString()).isEqualTo("order.created");
            assertThat(v2.getProps().getHeaders().get("event-version")).isEqualTo(2);
        }
    }

    private GetResponse awaitEventFor(String orderId) {
        return awaitEventFor(orderId, queue);
    }

    private GetResponse awaitEventFor(String orderId, String observedQueue) {
        return Await.until("confirmation for order " + orderId + " on test queue " + observedQueue, () -> {
            try {
                GetResponse r;
                while ((r = channel.basicGet(observedQueue, true)) != null) {
                    if (orderId.equals(Api.JSON.readTree(r.getBody()).path("data").path("orderId").asText())) {
                        return r;
                    }
                }
                return null;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static Set<String> validate(JsonNode payload) throws IOException {
        return schema("order-created.v1.schema.json").validate(payload).stream()
                .map(ValidationMessage::getMessage).collect(Collectors.toSet());
    }

    private static JsonSchema schema(String filename) throws IOException {
        JsonNode schemaNode = Api.JSON.readTree(
                Files.readString(Env.CONTRACTS_DIR.resolve("events/" + filename)));
        SchemaValidatorsConfig config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
        return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaNode, config);
    }
}
