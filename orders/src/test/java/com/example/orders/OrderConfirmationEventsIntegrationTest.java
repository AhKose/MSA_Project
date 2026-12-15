package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.orders.domain.DeliveryDetails;
import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.ReservationOutcome;

/**
 * Delivery option storage and the v1 + v2 confirmation events, against a real PostgreSQL with all migrations.
 * Inventory is mocked at its HTTP client; publishing is switched off, so the outbox rows can be inspected.
 */
@SpringBootTest(properties = {
        "orders.cancellation.poll-interval-ms=3600000",
        "orders.cancellation.initial-delay-ms=3600000",
        "orders.outbox.poll-interval-ms=3600000"})
@Testcontainers(disabledWithoutDocker = true)
class OrderConfirmationEventsIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12-alpine3.24");

    @MockitoBean
    InventoryClient inventory;

    @MockitoBean
    RabbitTemplate rabbit;

    @Autowired
    OrderService service;

    @Autowired
    OrderRepository orders;

    @Autowired
    JdbcClient jdbc;

    private static DeliveryDetails details(DeliveryOption option) {
        return new DeliveryDetails("Ada Lovelace", "ada@example.com", "1 Analytical Way", null, "London", "NW1 6XE",
                "United Kingdom", option);
    }

    private record Row(UUID eventId, String eventType, int eventVersion, String routingKey, String payload) {
    }

    private Map<String, Row> outboxFor(UUID orderId) {
        return jdbc.sql("""
                        SELECT event_id, event_type, event_version, routing_key, payload::text AS payload
                        FROM outbox WHERE aggregate_id = ?""")
                .param(orderId)
                .query((rs, n) -> new Row(rs.getObject("event_id", UUID.class), rs.getString("event_type"),
                        rs.getInt("event_version"), rs.getString("routing_key"), rs.getString("payload")))
                .list().stream().collect(Collectors.toMap(Row::routingKey, r -> r));
    }

    @ParameterizedTest
    @EnumSource(DeliveryOption.class)
    void checkoutStoresTheOptionAndQueuesOneV1AndOneV2ForTheSameOrder(DeliveryOption option) {
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.Reserved());

        Order order = service.create(List.of(new Order.OrderLine("KB-001", 2)), details(option));

        assertThat(order.deliveryOption()).isEqualTo(option);
        assertThat(orders.findById(order.id())).get().extracting(Order::deliveryOption).isEqualTo(option);
        Map<String, Row> events = outboxFor(order.id());
        assertThat(events).containsOnlyKeys("order.created.v1", "order.created.v2");
        Row v1 = events.get("order.created.v1");
        Row v2 = events.get("order.created.v2");
        assertThat(v1.eventVersion()).isEqualTo(1);
        assertThat(v2.eventVersion()).isEqualTo(2);
        assertThat(v1.eventId()).isNotEqualTo(v2.eventId());
        assertThat(v1.payload()).doesNotContain("deliveryOption").contains("\"eventId\": \"" + v1.eventId() + "\"");
        assertThat(v2.payload()).contains("\"deliveryOption\": \"" + option + "\"", "\"eventVersion\": 2",
                "\"eventId\": \"" + v2.eventId() + "\"", "\"orderId\": \"" + order.id() + "\"");
        assertThat(v1.payload() + v2.payload()).doesNotContain("ada@example.com", "Lovelace", "Analytical", "NW1 6XE");
    }

    @Test
    void legacyOrderCreationUsesStandard() {
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.Reserved());

        Order order = service.create(List.of(new Order.OrderLine("MS-002", 1)));

        assertThat(orders.findById(order.id())).get().extracting(Order::deliveryOption).isEqualTo(DeliveryOption.STANDARD);
        assertThat(outboxFor(order.id()).get("order.created.v2").payload()).contains("\"deliveryOption\": \"STANDARD\"");
    }

    @Test
    void rejectedOrdersKeepTheirOptionButPublishNothing() {
        when(inventory.reserve(any(), anyList()))
                .thenReturn(new ReservationOutcome.InsufficientStock(List.of(new ReservationOutcome.Shortage("KB-001", 9, 1))));

        assertThatThrownBy(() -> service.create(List.of(new Order.OrderLine("KB-001", 9)), details(DeliveryOption.EXPRESS)))
                .isInstanceOfSatisfying(OrderService.InsufficientStockException.class, e -> {
                    assertThat(orders.findById(e.orderId())).get().extracting(Order::deliveryOption)
                            .isEqualTo(DeliveryOption.EXPRESS);
                    assertThat(outboxFor(e.orderId())).isEmpty();
                });
    }

    @Test
    void theDatabaseOnlyAcceptsKnownOptions() {
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO orders (id, status, created_at, updated_at, delivery_option)
                        VALUES (?, 'PENDING', now(), now(), 'OVERNIGHT')""").param(UUID.randomUUID()).update())
                .hasMessageContaining("delivery_option");
    }
}
