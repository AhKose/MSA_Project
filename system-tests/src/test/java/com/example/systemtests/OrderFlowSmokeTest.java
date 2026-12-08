package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Black-box smoke tests of the order flow through the public gateway.
 * Stock assertions are relative to the stock read right before each action, after the demo data
 * has been reset to its known quantities, so the suite can be repeated against the same stack.
 */
@Tag("smoke")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OrderFlowSmokeTest {

    static final String KEYBOARD = "KB-001";
    static final String MOUSE = "MS-002";
    static final String CABLE_ORGANIZER = "CB-005";

    @BeforeAll
    static void freshDemoData() {
        Compose.loadDemoData();
        Map<String, Api.Stock> stock = Api.stock();
        assertThat(stock.get(KEYBOARD)).as("demo stock of %s after demo-data load", KEYBOARD).isNotNull()
                .extracting(Api.Stock::available).isEqualTo(25);
        assertThat(stock.get(CABLE_ORGANIZER)).as("demo stock of %s after demo-data load", CABLE_ORGANIZER)
                .isNotNull().extracting(Api.Stock::available).isEqualTo(3);
    }

    @Test
    @Order(1)
    @DisplayName("successful multi-item order: CONFIRMED, reserved, stock decremented, notification stored")
    void successfulOrder() {
        Map<String, Api.Stock> before = Api.stock();

        Api.Response created = Api.createOrder(ordered(KEYBOARD, 2, MOUSE, 1));
        assertThat(created.status()).as("POST /api/orders status, body=%s", created.raw()).isEqualTo(201);
        assertThat(created.body().get("status").asText()).as("status in create response").isEqualTo("CONFIRMED");
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        assertThat(created.location()).as("Location header").isEqualTo("/api/orders/" + orderId);

        // Order status is exposed by Orders.
        Api.Response order = Api.get("/api/orders/" + orderId);
        assertThat(order.status()).as("GET order, body=%s", order.raw()).isEqualTo(200);
        assertThat(order.body().get("status").asText()).as("order status").isEqualTo("CONFIRMED");
        assertThat(quantities(order.body().get("items"))).as("order items")
                .isEqualTo(Map.of(KEYBOARD, 2, MOUSE, 1));

        // The reservation is owned and exposed by Inventory.
        Api.Response reservation = Api.get("/api/reservations/" + orderId);
        assertThat(reservation.status()).as("GET reservation, body=%s", reservation.raw()).isEqualTo(200);
        assertThat(reservation.body().get("status").asText()).as("reservation status").isEqualTo("RESERVED");
        assertThat(quantities(reservation.body().get("items"))).as("reserved quantities")
                .isEqualTo(Map.of(KEYBOARD, 2, MOUSE, 1));

        // Stock changed by exactly the ordered quantities and nothing else.
        Map<String, Api.Stock> after = Api.stock();
        assertThat(after.get(KEYBOARD)).as("stock of %s", KEYBOARD)
                .isEqualTo(new Api.Stock(before.get(KEYBOARD).available() - 2, before.get(KEYBOARD).reserved() + 2));
        assertThat(after.get(MOUSE)).as("stock of %s", MOUSE)
                .isEqualTo(new Api.Stock(before.get(MOUSE).available() - 1, before.get(MOUSE).reserved() + 1));
        before.keySet().stream().filter(s -> !s.equals(KEYBOARD) && !s.equals(MOUSE))
                .forEach(s -> assertThat(after.get(s)).as("untouched stock of %s", s).isEqualTo(before.get(s)));

        // Notification arrives asynchronously.
        JsonNode notification = Api.awaitNotification(orderId);
        assertThat(notification.get("orderId").asText()).as("notification orderId").isEqualTo(orderId.toString());
        assertThat(notification.get("type").asText()).as("notification type").isEqualTo("ORDER_CONFIRMED");
        assertThat(Api.notificationsFor(orderId)).as("exactly one notification per confirmed order").hasSize(1);
    }

    @Test
    @Order(2)
    @DisplayName("insufficient stock on one item: documented 409, no partial reservation, no notification")
    void insufficientStock() {
        Map<String, Api.Stock> before = Api.stock();
        int tooMany = before.get(CABLE_ORGANIZER).available() + 1;

        // KEYBOARD alone could be reserved; CABLE_ORGANIZER cannot. The whole order must be refused.
        Api.Response rejected = Api.createOrder(ordered(KEYBOARD, 1, CABLE_ORGANIZER, tooMany));
        assertThat(rejected.status()).as("POST /api/orders status, body=%s", rejected.raw()).isEqualTo(409);
        assertThat(rejected.contentType()).as("problem content type").startsWith("application/problem+json");
        JsonNode problem = rejected.body();
        assertThat(problem.get("type").asText()).as("problem type").isEqualTo("urn:msa-v0:problem:insufficient-stock");
        assertThat(problem.get("title").asText()).isEqualTo("Insufficient stock");
        assertThat(problem.get("shortages")).as("shortages").hasSize(1);
        JsonNode shortage = problem.get("shortages").get(0);
        assertThat(shortage.get("sku").asText()).isEqualTo(CABLE_ORGANIZER);
        assertThat(shortage.get("requested").asInt()).isEqualTo(tooMany);
        assertThat(shortage.get("available").asInt()).isEqualTo(before.get(CABLE_ORGANIZER).available());
        UUID orderId = UUID.fromString(problem.get("orderId").asText());

        assertThat(Api.stock()).as("stock (available and reserved) must be unchanged for every product")
                .isEqualTo(before);

        Api.Response reservation = Api.get("/api/reservations/" + orderId);
        assertThat(reservation.status()).as("no reservation may exist for the rejected order, got %s", reservation.raw())
                .isEqualTo(404);

        Api.Response order = Api.get("/api/orders/" + orderId);
        assertThat(order.status()).isEqualTo(200);
        assertThat(order.body().get("status").asText()).as("rejected order status").isEqualTo("REJECTED");
        assertThat(order.body().get("rejectionReason").asText()).isEqualTo("INSUFFICIENT_STOCK");

        // Prove absence of a notification without a blind sleep: an order confirmed AFTER the rejected one
        // is delivered through the same outbox and queue, so once its notification exists, any notification
        // for the rejected order would have been stored too.
        Api.Response sentinel = Api.createOrder(ordered(MOUSE, 1));
        assertThat(sentinel.status()).as("sentinel order, body=%s", sentinel.raw()).isEqualTo(201);
        Api.awaitNotification(UUID.fromString(sentinel.body().get("orderId").asText()));
        Await.sleep(Duration.ofSeconds(1));
        assertThat(Api.notificationsFor(orderId)).as("notifications for rejected order %s", orderId).isEmpty();
    }

    @Test
    @Order(3)
    @DisplayName("orders, reservations and notifications survive an application service restart")
    void persistenceAcrossRestart() {
        Api.Response created = Api.createOrder(ordered(KEYBOARD, 1));
        assertThat(created.status()).as("POST /api/orders, body=%s", created.raw()).isEqualTo(201);
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        JsonNode notificationBefore = Api.awaitNotification(orderId);
        JsonNode orderBefore = Api.get("/api/orders/" + orderId).body();
        JsonNode reservationBefore = Api.get("/api/reservations/" + orderId).body();
        Map<String, Api.Stock> stockBefore = Api.stock();

        Compose.restartApplicationServices();

        Api.Response order = Await.until("Orders API answering after restart",
                () -> { Api.Response r = Api.get("/api/orders/" + orderId); return r.status() == 200 ? r : null; });
        assertThat(order.body()).as("order after restart").isEqualTo(orderBefore);

        Api.Response reservation = Api.get("/api/reservations/" + orderId);
        assertThat(reservation.status()).as("reservation after restart: %s", reservation.raw()).isEqualTo(200);
        assertThat(reservation.body()).as("reservation after restart").isEqualTo(reservationBefore);

        JsonNode notifications = Api.notificationsFor(orderId);
        assertThat(notifications).as("notifications after restart").hasSize(1);
        assertThat(notifications.get(0)).as("notification after restart").isEqualTo(notificationBefore);

        assertThat(Api.stock()).as("stock after restart").isEqualTo(stockBefore);
    }

    @Test
    @Order(4)
    @DisplayName("invalid requests return documented problem details")
    void validation() {
        Api.Response empty = Api.post("/api/orders", Map.of("items", java.util.List.of()));
        assertThat(empty.status()).as("empty items, body=%s", empty.raw()).isEqualTo(400);

        Api.Response unknown = Api.createOrder(ordered("NO-SUCH-SKU", 1));
        assertThat(unknown.status()).as("unknown SKU, body=%s", unknown.raw()).isEqualTo(422);
        assertThat(unknown.body().get("unknownSkus").get(0).asText()).isEqualTo("NO-SUCH-SKU");

        Api.Response missing = Api.get("/api/orders/" + UUID.randomUUID());
        assertThat(missing.status()).as("unknown order").isEqualTo(404);

        Api.Response adminViaGateway = Api.post("/api/reservations",
                Map.of("orderId", UUID.randomUUID().toString(), "items", java.util.List.of()));
        assertThat(adminViaGateway.status()).as("internal reservation API must not be writable via the gateway")
                .isEqualTo(403);
        assertThat(adminViaGateway.contentType()).startsWith("application/problem+json");

        Api.Response stockAdminViaGateway = Api.post("/api/products", java.util.List.of());
        assertThat(stockAdminViaGateway.status()).as("stock administration must not be reachable via the gateway")
                .isEqualTo(403);
    }

    private static Map<String, Integer> ordered(Object... skuQty) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < skuQty.length; i += 2) {
            m.put((String) skuQty[i], (Integer) skuQty[i + 1]);
        }
        return m;
    }

    private static Map<String, Integer> quantities(JsonNode items) {
        Map<String, Integer> m = new LinkedHashMap<>();
        items.forEach(i -> m.put(i.get("sku").asText(), i.get("quantity").asInt()));
        return m;
    }
}
