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
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.domain.Order;
import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.OrderStatus;
import com.example.orders.outbox.OrderCreatedEventV1;

/** Producer-side contract test: the serialized event must satisfy the checked-in v1 schema. */
class OrderCreatedEventV1SchemaTest {

    private static final Path SCHEMA = Path.of("..", "contracts", "events", "order-created.v1.schema.json");

    @Test
    void serializedEventMatchesCheckedInSchema() throws Exception {
        Instant created = Instant.parse("2026-11-30T10:15:30.101234Z");
        Order order = new Order(UUID.randomUUID(), OrderStatus.CONFIRMED, null, created, created.plusMillis(20),
                List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1)), DeliveryOption.STANDARD);

        String json = JsonMapper.builder().build().writeValueAsString(OrderCreatedEventV1.from(UUID.randomUUID(), order));

        assertThat(validate(json)).as("schema violations for %s", json).isEmpty();
        assertThat(json).contains("\"eventVersion\":1").contains("\"eventType\":\"order.created\"");
    }

    @Test
    void routingKeyCarriesTheMajorVersion() {
        assertThat(OrderCreatedEventV1.ROUTING_KEY)
                .isEqualTo(OrderCreatedEventV1.EVENT_TYPE + ".v" + OrderCreatedEventV1.EVENT_VERSION);
    }

    private static Set<String> validate(String json) throws Exception {
        ObjectMapper jackson2 = new ObjectMapper();
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(
                jackson2.readTree(Files.readString(SCHEMA)),
                SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build());
        return schema.validate(jackson2.readTree(json)).stream()
                .map(ValidationMessage::getMessage)
                .collect(Collectors.toSet());
    }
}
