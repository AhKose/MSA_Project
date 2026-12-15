package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.domain.DeliveryDetails;
import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.domain.OrderStatus;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.ReservationOutcome;
import com.example.orders.outbox.OrderCreatedEventV1;
import com.example.orders.outbox.OrderCreatedEventV2;
import com.example.orders.outbox.OutboxRepository;

/**
 * Producer side of the rolling upgrade: every confirmation writes one unchanged order.created.v1 and one
 * order.created.v2 (with the delivery option) for the same order, with distinct event IDs, both conforming to their
 * checked-in closed schemas.
 */
class OrderCreatedV2PublicationTest {

    private static final Path EVENTS = Path.of("..", "contracts", "events");
    private static final ObjectMapper JACKSON2 = new ObjectMapper();
    private static final List<Order.OrderLine> LINES =
            List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1));

    private OrderRepository orders;
    private OutboxRepository outbox;
    private InventoryClient inventory;
    private OrderService service;
    private final Map<UUID, DeliveryOption> stored = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        orders = mock(OrderRepository.class);
        outbox = mock(OutboxRepository.class);
        inventory = mock(InventoryClient.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        // The mocked repository returns the option that was stored for the order.
        org.mockito.Mockito.doAnswer(inv -> stored.put(inv.getArgument(0), inv.getArgument(3)))
                .when(orders).insertPending(any(), anyList(), any(), any(DeliveryOption.class), any());
        when(orders.findById(any())).thenAnswer(inv -> {
            UUID id = inv.getArgument(0);
            Instant t = Instant.parse("2026-12-15T10:15:30.123456Z");
            return Optional.of(new Order(id, OrderStatus.CONFIRMED, null, t.minusMillis(20), t, LINES, stored.get(id)));
        });
        service = new OrderService(orders, outbox, inventory, tx, JsonMapper.builder().build());
    }

    private Map<Integer, OutboxRepository.OutboxMessage> publishedByVersion() {
        ArgumentCaptor<OutboxRepository.OutboxMessage> captor = ArgumentCaptor.forClass(OutboxRepository.OutboxMessage.class);
        verify(outbox, times(2)).insert(captor.capture());
        return captor.getAllValues().stream()
                .collect(Collectors.toMap(OutboxRepository.OutboxMessage::eventVersion, Function.identity()));
    }

    @ParameterizedTest
    @EnumSource(DeliveryOption.class)
    void checkoutConfirmationWritesV1AndV2ForTheSameOrder(DeliveryOption option) throws Exception {
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.Reserved());
        DeliveryDetails delivery = new DeliveryDetails("Ada Lovelace", "ada@example.com", "1 Analytical Way", null,
                "London", "NW1 6XE", "United Kingdom");

        Order order = service.create(LINES, delivery, option);

        assertThat(order.deliveryOption()).isEqualTo(option);
        verify(orders).insertPending(eq(order.id()), anyList(), eq(delivery), eq(option), any());
        Map<Integer, OutboxRepository.OutboxMessage> events = publishedByVersion();
        OutboxRepository.OutboxMessage v1 = events.get(1);
        OutboxRepository.OutboxMessage v2 = events.get(2);

        assertThat(v1.routingKey()).isEqualTo("order.created.v1");
        assertThat(v2.routingKey()).isEqualTo("order.created.v2");
        assertThat(v1.eventType()).isEqualTo("order.created").isEqualTo(v2.eventType());
        assertThat(v1.aggregateId()).isEqualTo(order.id()).isEqualTo(v2.aggregateId());
        assertThat(v1.eventId()).as("distinct logical events").isNotEqualTo(v2.eventId());

        JsonNode p1 = JACKSON2.readTree(v1.payload());
        JsonNode p2 = JACKSON2.readTree(v2.payload());
        assertThat(validate("order-created.v1.schema.json", v1.payload())).as("v1 %s", v1.payload()).isEmpty();
        assertThat(validate("order-created.v2.schema.json", v2.payload())).as("v2 %s", v2.payload()).isEmpty();
        assertThat(p1.has("data") && !p1.get("data").has("deliveryOption")).as("v1 body unchanged").isTrue();
        assertThat(p2.at("/data/deliveryOption").asText()).isEqualTo(option.name());
        assertThat(p1.get("eventId").asText()).isEqualTo(v1.eventId().toString());
        assertThat(p2.get("eventId").asText()).isEqualTo(v2.eventId().toString());
        assertThat(p2.get("eventVersion").asInt()).isEqualTo(2);
        // Same confirmation: same order, items, timestamps.
        assertThat(p2.at("/data/orderId")).isEqualTo(p1.at("/data/orderId"));
        assertThat(p2.at("/data/items")).isEqualTo(p1.at("/data/items"));
        assertThat(p2.get("occurredAt")).isEqualTo(p1.get("occurredAt"));
        assertThat(p2.at("/data/createdAt")).isEqualTo(p1.at("/data/createdAt"));
        for (String payload : List.of(v1.payload(), v2.payload())) {
            assertThat(payload).doesNotContain("ada@example.com", "Ada Lovelace", "Analytical", "NW1 6XE", "London");
        }
    }

    @Test
    void legacyOrderCreationIsStandard() throws Exception {
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.Reserved());

        Order order = service.create(LINES);

        assertThat(order.deliveryOption()).isEqualTo(DeliveryOption.STANDARD);
        verify(orders).insertPending(eq(order.id()), anyList(), eq(null), eq(DeliveryOption.STANDARD), any());
        assertThat(JACKSON2.readTree(publishedByVersion().get(2).payload()).at("/data/deliveryOption").asText())
                .isEqualTo("STANDARD");
    }

    @Test
    void rejectedOrderPublishesNeitherVersion() {
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.InsufficientStock(
                List.of(new ReservationOutcome.Shortage("KB-001", 2, 1))));

        assertThatThrownBy(() -> service.create(LINES, null, DeliveryOption.EXPRESS))
                .isInstanceOf(OrderService.InsufficientStockException.class);
        verify(outbox, never()).insert(any());
    }

    // ---- v2 schema -----------------------------------------------------------------------------------------------

    @Test
    void v2ExampleAndSerializerMatchTheSchemaAndV1StaysV1() throws Exception {
        assertThat(validate("order-created.v2.schema.json", Files.readString(EVENTS.resolve("order-created.v2.example.json"))))
                .isEmpty();
        Order order = new Order(UUID.randomUUID(), OrderStatus.CONFIRMED, null, Instant.parse("2026-12-15T10:15:30Z"),
                Instant.parse("2026-12-15T10:15:30.5Z"), LINES, DeliveryOption.EXPRESS);
        String v2 = JsonMapper.builder().build().writeValueAsString(OrderCreatedEventV2.from(UUID.randomUUID(), order));
        String v1 = JsonMapper.builder().build().writeValueAsString(OrderCreatedEventV1.from(UUID.randomUUID(), order));
        assertThat(validate("order-created.v2.schema.json", v2)).isEmpty();
        assertThat(validate("order-created.v1.schema.json", v1)).isEmpty();
        assertThat(validate("order-created.v1.schema.json", v2)).as("a v2 payload is not a v1 payload").isNotEmpty();
        assertThat(validate("order-created.v2.schema.json", v1)).as("a v1 payload is not a v2 payload").isNotEmpty();
        assertThat(OrderCreatedEventV2.ROUTING_KEY).isEqualTo(OrderCreatedEventV2.EVENT_TYPE + ".v" + OrderCreatedEventV2.EVENT_VERSION);
    }

    @Test
    void v2SchemaIsClosedAndRequiresAValidDeliveryOption() throws Exception {
        ObjectNode example = (ObjectNode) JACKSON2.readTree(Files.readString(EVENTS.resolve("order-created.v2.example.json")));
        ObjectNode missing = example.deepCopy();
        ((ObjectNode) missing.get("data")).remove("deliveryOption");
        ObjectNode invalid = example.deepCopy();
        ((ObjectNode) invalid.get("data")).put("deliveryOption", "OVERNIGHT");
        ObjectNode lowercase = example.deepCopy();
        ((ObjectNode) lowercase.get("data")).put("deliveryOption", "express");
        ObjectNode address = example.deepCopy();
        ((ObjectNode) address.get("data")).put("deliveryAddress", "1 Analytical Way");
        ObjectNode extraTop = example.deepCopy();
        extraTop.put("customerEmail", "ada@example.com");
        ObjectNode extraItem = example.deepCopy();
        ((ObjectNode) extraItem.at("/data/items/0")).put("name", "Keyboard");
        ObjectNode version1 = example.deepCopy();
        version1.put("eventVersion", 1);
        for (ObjectNode bad : List.of(missing, invalid, lowercase, address, extraTop, extraItem, version1)) {
            assertThat(validate("order-created.v2.schema.json", bad.toString())).as("violations for %s", bad).isNotEmpty();
        }
    }

    private static Set<String> validate(String schemaFile, String json) throws Exception {
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(
                JACKSON2.readTree(Files.readString(EVENTS.resolve(schemaFile))),
                SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build());
        return schema.validate(JACKSON2.readTree(json)).stream().map(ValidationMessage::getMessage).collect(Collectors.toSet());
    }
}
