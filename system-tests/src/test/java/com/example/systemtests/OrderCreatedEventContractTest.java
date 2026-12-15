package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
        assertThat(Api.get("/api/orders/" + orderId).body().path("deliveryOption").asText()).isEqualTo("STANDARD");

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
        assertThat(Api.get("/api/orders/" + orderId).body().path("deliveryOption").asText()).isEqualTo("STANDARD");

        GetResponse delivery = awaitEventFor(orderId);
        String raw = new String(delivery.getBody(), StandardCharsets.UTF_8);
        assertThat(validate(Api.JSON.readTree(raw))).as("schema violations of %s", raw).isEmpty();
        assertThat(raw).as("order.created.v1 payload must not carry checkout details")
                .doesNotContain(contact.email(), contact.name(), contact.line1(), contact.postalCode(), contact.city());
        Api.awaitNotification(UUID.fromString(orderId));
    }

    private GetResponse awaitEventFor(String orderId) {
        return awaitEventFor(orderId, queue);
    }

    @ParameterizedTest
    @ValueSource(strings = {"STANDARD", "EXPRESS"})
    void checkoutPublishesBothVersionsWithMatchingOrderData(String deliveryOption) throws Exception {
        Compose.loadDemoData();
        String v2Key = "order.created.v2";
        String v2Queue = queue + ".v2";
        channel.queueDeclare(v2Queue, false, true, true, Map.of());
        channel.queueBind(v2Queue, EXCHANGE, v2Key);
        Api.Response created = Api.checkout(Map.of("KB-001", 1), Api.Contact.unique(), deliveryOption);
        assertThat(created.status()).as("%s", created.raw()).isEqualTo(201);
        String orderId = created.body().path("orderId").asText();
        assertThat(Api.get("/api/orders/" + orderId).body().path("deliveryOption").asText()).isEqualTo(deliveryOption);

        JsonNode v1 = Api.JSON.readTree(awaitEventFor(orderId).getBody());
        GetResponse delivery = awaitEventFor(orderId, v2Queue);
        JsonNode v2 = Api.JSON.readTree(delivery.getBody());
        assertThat(validate(v1)).isEmpty();
        assertThat(validate(v2, "order-created.v2.schema.json")).isEmpty();
        ObjectNode invalid = v2.deepCopy();
        ((ObjectNode) invalid.path("data").path("items").get(0)).put("description", "unexpected field");
        assertThat(validate(invalid, "order-created.v2.schema.json")).isNotEmpty();
        assertThat(validate(Api.JSON.readTree(Env.CONTRACTS_DIR.resolve("events/order-created.v2.example.json").toFile()),
                "order-created.v2.schema.json")).isEmpty();
        assertThat(v2.path("eventId").asText()).isNotEqualTo(v1.path("eventId").asText());
        assertThat(v2.path("occurredAt")).isEqualTo(v1.path("occurredAt"));
        ObjectNode v2Data = v2.path("data").deepCopy();
        assertThat(v2Data.remove("deliveryOption").asText()).isEqualTo(deliveryOption);
        assertThat(v2Data).isEqualTo(v1.path("data"));

        assertThat(delivery.getEnvelope().getExchange()).isEqualTo(EXCHANGE);
        assertThat(delivery.getEnvelope().getRoutingKey()).isEqualTo(v2Key);
        assertThat(delivery.getProps().getContentType()).isEqualTo("application/json");
        assertThat(delivery.getProps().getType()).isEqualTo(v2Key);
        assertThat(delivery.getProps().getMessageId()).isEqualTo(v2.path("eventId").asText());
        assertThat(String.valueOf(delivery.getProps().getHeaders().get("event-type"))).isEqualTo("order.created");
        assertThat(delivery.getProps().getHeaders().get("event-version")).isEqualTo(2);
        assertThat(Compose.sql("orders_svc", "orders", "SELECT count(*) FROM outbox WHERE aggregate_id = '"
                + UUID.fromString(orderId) + "' AND event_type = 'order.created'")).isEqualTo("2");
    }

    private GetResponse awaitEventFor(String orderId, String targetQueue) {
        return Await.until("order.created for order " + orderId + " on test queue " + targetQueue, () -> {
            try {
                GetResponse r;
                while ((r = channel.basicGet(targetQueue, true)) != null) {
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
        return validate(payload, "order-created.v1.schema.json");
    }

    private static Set<String> validate(JsonNode payload, String schemaFile) throws IOException {
        JsonNode schemaNode = Api.JSON.readTree(
                Files.readString(Env.CONTRACTS_DIR.resolve("events").resolve(schemaFile)));
        SchemaValidatorsConfig config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaNode, config);
        return schema.validate(payload).stream().map(ValidationMessage::getMessage).collect(Collectors.toSet());
    }
}
