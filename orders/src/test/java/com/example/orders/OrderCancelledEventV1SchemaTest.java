package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.domain.Order;
import com.example.orders.outbox.OrderCancelledEventV1;

/** Producer-side contract test: the serialized cancellation event must satisfy the checked-in, closed v1 schema. */
class OrderCancelledEventV1SchemaTest {

    private static final Path EVENTS = Path.of("..", "contracts", "events");
    private static final ObjectMapper JACKSON2 = new ObjectMapper();

    @Test
    void serializedEventMatchesCheckedInSchema() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String json = JsonMapper.builder().build().writeValueAsString(OrderCancelledEventV1.from(eventId, orderId,
                Instant.parse("2026-12-01T10:00:00.123456Z"),
                List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1))));

        assertThat(validate(json)).as("schema violations for %s", json).isEmpty();
        JsonNode node = JACKSON2.readTree(json);
        assertThat(node.get("eventId").asText()).isEqualTo(eventId.toString());
        assertThat(node.get("eventType").asText()).isEqualTo("order.cancelled");
        assertThat(node.get("eventVersion").asInt()).isEqualTo(1);
        assertThat(node.get("occurredAt").asText()).isEqualTo("2026-12-01T10:00:00.123456Z");
        assertThat(node.get("producer").asText()).isEqualTo("orders");
        assertThat(node.at("/data/orderId").asText()).isEqualTo(orderId.toString());
        assertThat(node.at("/data/status").asText()).isEqualTo("CANCELLED");
        assertThat(node.at("/data/items")).hasSize(2);
    }

    @Test
    void checkedInExampleMatchesSchema() throws Exception {
        assertThat(validate(Files.readString(EVENTS.resolve("order-cancelled.v1.example.json")))).isEmpty();
    }

    @Test
    void schemaIsClosedAndBounded() throws Exception {
        ObjectNode example = (ObjectNode) JACKSON2.readTree(Files.readString(EVENTS.resolve("order-cancelled.v1.example.json")));

        ObjectNode extraTop = example.deepCopy();
        extraTop.put("extra", 1);
        ObjectNode extraData = example.deepCopy();
        ((ObjectNode) extraData.get("data")).put("createdAt", "2026-12-01T10:00:00Z");
        ObjectNode extraItem = example.deepCopy();
        ((ObjectNode) extraItem.at("/data/items/0")).put("name", "Keyboard");
        ObjectNode noItems = example.deepCopy();
        ((ObjectNode) noItems.get("data")).putArray("items");
        ObjectNode badQuantity = example.deepCopy();
        ((ObjectNode) badQuantity.at("/data/items/0")).put("quantity", 1001);
        ObjectNode badSku = example.deepCopy();
        ((ObjectNode) badSku.at("/data/items/0")).put("sku", "KB 001");
        ObjectNode noTimezone = example.deepCopy();
        noTimezone.put("occurredAt", "2026-12-01T10:00:00");
        ObjectNode wrongStatus = example.deepCopy();
        ((ObjectNode) wrongStatus.get("data")).put("status", "CONFIRMED");

        for (ObjectNode invalid : List.of(extraTop, extraData, extraItem, noItems, badQuantity, badSku, noTimezone, wrongStatus)) {
            assertThat(validate(invalid.toString())).as("violations for %s", invalid).isNotEmpty();
        }
    }

    @Test
    void routingKeyCarriesTheMajorVersion() {
        assertThat(OrderCancelledEventV1.ROUTING_KEY).isEqualTo("order.cancelled.v1")
                .isEqualTo(OrderCancelledEventV1.EVENT_TYPE + ".v" + OrderCancelledEventV1.EVENT_VERSION);
    }

    private static Set<String> validate(String json) throws Exception {
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(
                JACKSON2.readTree(Files.readString(EVENTS.resolve("order-cancelled.v1.schema.json"))),
                SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build());
        return schema.validate(JACKSON2.readTree(json)).stream()
                .map(ValidationMessage::getMessage)
                .collect(Collectors.toSet());
    }
}
