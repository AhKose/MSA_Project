package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderStatus;
import com.example.orders.outbox.OrderCreatedEventV1;
import com.example.orders.outbox.OrderCreatedEventV2;

/** Producer-side contract test for order.created v2, and proof that v1 stays exactly as it was. */
class OrderCreatedEventV2SchemaTest {

    private static final Path EVENTS = Path.of("..", "contracts", "events");
    private static final ObjectMapper JACKSON2 = new ObjectMapper();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Order order(DeliveryOption option) {
        Instant created = Instant.parse("2026-12-15T10:15:30.101234Z");
        return new Order(UUID.randomUUID(), OrderStatus.CONFIRMED, null, created, created.plusMillis(20),
                List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1)), option);
    }

    @ParameterizedTest
    @EnumSource(DeliveryOption.class)
    void serializedV2MatchesCheckedInSchemaAndCarriesTheDeliveryOption(DeliveryOption option) throws Exception {
        Order order = order(option);
        String json = JSON.writeValueAsString(OrderCreatedEventV2.from(UUID.randomUUID(), order));

        assertThat(validate("order-created.v2.schema.json", json)).as("v2 schema violations for %s", json).isEmpty();
        var node = JACKSON2.readTree(json);
        assertThat(node.get("eventVersion").asInt()).isEqualTo(2);
        assertThat(node.at("/data/deliveryOption").asText()).isEqualTo(option.name());
        assertThat(node.at("/data/orderId").asText()).isEqualTo(order.id().toString());
    }

    @ParameterizedTest
    @EnumSource(DeliveryOption.class)
    void v1StaysUnchangedWhateverTheDeliveryOption(DeliveryOption option) throws Exception {
        Order order = order(option);
        UUID eventId = UUID.randomUUID();
        String json = JSON.writeValueAsString(OrderCreatedEventV1.from(eventId, order));

        assertThat(validate("order-created.v1.schema.json", json)).as("v1 schema violations").isEmpty();
        assertThat(json).doesNotContain("deliveryOption", option == DeliveryOption.EXPRESS ? "EXPRESS" : "STANDARD");
        // Field set and order exactly as before T3.
        assertThat(JACKSON2.readTree(json).fieldNames()).toIterable()
                .containsExactly("eventId", "eventType", "eventVersion", "occurredAt", "producer", "data");
        assertThat(JACKSON2.readTree(json).get("data").fieldNames()).toIterable()
                .containsExactly("orderId", "status", "createdAt", "items");
    }

    @Test
    void v1AndV2OfTheSameOrderShareEverythingButEventIdVersionAndDeliveryOption() throws Exception {
        Order order = order(DeliveryOption.EXPRESS);
        ObjectNode v1 = (ObjectNode) JACKSON2.readTree(JSON.writeValueAsString(OrderCreatedEventV1.from(UUID.randomUUID(), order)));
        ObjectNode v2 = (ObjectNode) JACKSON2.readTree(JSON.writeValueAsString(OrderCreatedEventV2.from(UUID.randomUUID(), order)));

        assertThat(v2.get("eventId")).isNotEqualTo(v1.get("eventId"));
        ((ObjectNode) v2.get("data")).remove("deliveryOption");
        for (ObjectNode n : List.of(v1, v2)) {
            n.remove("eventId");
            n.remove("eventVersion");
        }
        assertThat(v2).isEqualTo(v1);
    }

    @Test
    void checkedInV2ExampleMatchesSchema() throws Exception {
        assertThat(validate("order-created.v2.schema.json", Files.readString(EVENTS.resolve("order-created.v2.example.json"))))
                .isEmpty();
    }

    @Test
    void v2SchemaIsClosedAndRequiresAValidDeliveryOption() throws Exception {
        String example = Files.readString(EVENTS.resolve("order-created.v2.example.json"));
        for (String pointer : List.of("", "/data", "/data/items/0")) {
            ObjectNode payload = (ObjectNode) JACKSON2.readTree(example);
            ObjectNode target = pointer.isEmpty() ? payload : (ObjectNode) payload.at(pointer);
            target.put("email", "ada@example.com");
            assertThat(validate("order-created.v2.schema.json", payload.toString())).as("extra property at '%s'", pointer)
                    .isNotEmpty();
        }
        ObjectNode missing = (ObjectNode) JACKSON2.readTree(example);
        ((ObjectNode) missing.get("data")).remove("deliveryOption");
        assertThat(validate("order-created.v2.schema.json", missing.toString())).as("missing deliveryOption").isNotEmpty();
        assertThat(validate("order-created.v2.schema.json", example.replace("\"EXPRESS\"", "\"OVERNIGHT\""))).isNotEmpty();
        assertThat(validate("order-created.v2.schema.json", example.replace("\"EXPRESS\"", "\"express\""))).isNotEmpty();
        assertThat(validate("order-created.v2.schema.json", example.replace("\"eventVersion\": 2", "\"eventVersion\": 1")))
                .isNotEmpty();
        // A v2 payload is not a valid v1 payload (v1 stays closed).
        assertThat(validate("order-created.v1.schema.json", example)).isNotEmpty();
    }

    @Test
    void routingKeyCarriesTheMajorVersion() {
        assertThat(OrderCreatedEventV2.ROUTING_KEY)
                .isEqualTo(OrderCreatedEventV2.EVENT_TYPE + ".v" + OrderCreatedEventV2.EVENT_VERSION)
                .isEqualTo("order.created.v2");
    }

    private static Set<String> validate(String schemaFile, String json) throws Exception {
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(
                JACKSON2.readTree(Files.readString(EVENTS.resolve(schemaFile))),
                SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build());
        return schema.validate(JACKSON2.readTree(json)).stream()
                .map(ValidationMessage::getMessage)
                .collect(Collectors.toSet());
    }
}
