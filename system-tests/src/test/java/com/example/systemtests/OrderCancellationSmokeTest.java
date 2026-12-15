package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Black-box smoke tests of full order cancellation through the public gateway:
 * POST /api/orders/{orderId}/cancel, the stock released by Inventory, and the ORDER_CANCELLED notification.
 * Stock assertions are relative to values read right before each action.
 */
@Tag("smoke")
class OrderCancellationSmokeTest {

    static final String KEYBOARD = "KB-001";
    static final String MOUSE = "MS-002";
    static final String HUB = "HB-004";
    static final String CABLE_ORGANIZER = "CB-005";

    @BeforeAll
    static void freshDemoData() {
        Compose.loadDemoData();
    }

    @Test
    @DisplayName("cancelling a confirmed order: 200 CANCELLED, exact stock released, one ORDER_CANCELLED notification")
    void cancelConfirmedOrder() {
        // Another order holding the same SKU must keep its reservation.
        UUID otherOrder = confirmedOrder(Map.of(KEYBOARD, 1));
        UUID orderId = confirmedOrder(ordered(KEYBOARD, 2, MOUSE, 1));
        Api.awaitNotification(orderId); // the confirmation exists before the cancellation
        Map<String, Api.Stock> before = Api.stock();

        Api.Response cancelled = Api.cancelOrder(orderId);

        assertThat(cancelled.status()).as("POST cancel, body=%s", cancelled.raw()).isEqualTo(200);
        assertThat(cancelled.contentType()).startsWith("application/json");
        JsonNode body = cancelled.body();
        assertThat(fieldNames(body)).as("existing order response shape")
                .isEqualTo(Set.of("orderId", "status", "rejectionReason", "createdAt", "updatedAt", "items",
                        "deliveryOption")); // deliveryOption: additive since Orders API 1.4.0
        assertThat(body.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(body.get("status").asText()).as("status in cancel response").isEqualTo("CANCELLED");
        assertThat(quantities(body.get("items"))).isEqualTo(Map.of(KEYBOARD, 2, MOUSE, 1));

        Api.Response order = Api.get("/api/orders/" + orderId);
        assertThat(order.status()).isEqualTo(200);
        assertThat(order.body().get("status").asText()).as("order lookup after cancellation").isEqualTo("CANCELLED");
        assertThat(order.body()).as("lookup equals cancel response").isEqualTo(body);

        // Inventory released exactly the ordered quantities, per SKU; nothing else changed.
        Map<String, Api.Stock> after = Api.stock();
        assertThat(after.get(KEYBOARD)).as("stock of %s", KEYBOARD)
                .isEqualTo(new Api.Stock(before.get(KEYBOARD).available() + 2, before.get(KEYBOARD).reserved() - 2));
        assertThat(after.get(MOUSE)).as("stock of %s", MOUSE)
                .isEqualTo(new Api.Stock(before.get(MOUSE).available() + 1, before.get(MOUSE).reserved() - 1));
        before.keySet().stream().filter(s -> !s.equals(KEYBOARD) && !s.equals(MOUSE))
                .forEach(s -> assertThat(after.get(s)).as("untouched stock of %s", s).isEqualTo(before.get(s)));

        Api.Response reservation = Api.get("/api/reservations/" + orderId);
        assertThat(reservation.status()).isEqualTo(200);
        assertThat(reservation.body().get("status").asText()).as("released reservation").isEqualTo("RELEASED");
        assertThat(reservation.body().get("releasedAt").isNull()).as("releasedAt set").isFalse();
        Api.Response other = Api.get("/api/reservations/" + otherOrder);
        assertThat(other.body().get("status").asText()).as("other order's reservation").isEqualTo("RESERVED");

        JsonNode notification = Api.awaitCancellationNotification(orderId);
        assertThat(notification.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(notification.get("type").asText()).isEqualTo("ORDER_CANCELLED");
        assertThat(Api.notificationsOfType(orderId, "ORDER_CANCELLED")).as("one cancellation notification").hasSize(1);
        assertThat(Api.notificationsOfType(orderId, "ORDER_CONFIRMED")).as("confirmation notification kept").hasSize(1);
        assertThat(Api.get("/api/orders/" + otherOrder).body().get("status").asText()).isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("repeating the cancellation: 200, same order, no stock change, no second event or notification")
    void repeatedCancellationIsIdempotent() {
        UUID orderId = confirmedOrder(Map.of(HUB, 2));
        Api.Response first = Api.cancelOrder(orderId);
        assertThat(first.status()).as("first cancel, body=%s", first.raw()).isEqualTo(200);
        Api.awaitCancellationNotification(orderId);
        Map<String, Api.Stock> afterFirst = Api.stock();

        for (int i = 0; i < 2; i++) {
            Api.Response again = Api.cancelOrder(orderId);
            assertThat(again.status()).as("repeated cancel, body=%s", again.raw()).isEqualTo(200);
            assertThat(again.body()).as("repeated cancel returns the same cancelled order").isEqualTo(first.body());
        }
        assertThat(Api.stock()).as("stock after repeated cancellations").isEqualTo(afterFirst);

        // Sentinel instead of a blind wait: a later cancellation travels through the same outbox and queue,
        // so once its notification exists, a duplicate for the first order would have been stored too.
        UUID sentinel = confirmedOrder(Map.of(MOUSE, 1));
        assertThat(Api.cancelOrder(sentinel).status()).isEqualTo(200);
        Api.awaitCancellationNotification(sentinel);
        Await.sleep(Duration.ofSeconds(1));
        assertThat(Api.notificationsOfType(orderId, "ORDER_CANCELLED")).as("cancellation notifications").hasSize(1);
    }

    @Test
    @DisplayName("unknown order -> 404; never confirmed order -> 409 and nothing changes")
    void notCancellable() {
        Api.Response unknown = Api.cancelOrder(UUID.randomUUID());
        assertThat(unknown.status()).as("unknown order, body=%s", unknown.raw()).isEqualTo(404);
        assertThat(unknown.contentType()).startsWith("application/problem+json");

        Map<String, Api.Stock> before = Api.stock();
        Api.Response rejected = Api.createOrder(Map.of(CABLE_ORGANIZER, before.get(CABLE_ORGANIZER).available() + 1));
        assertThat(rejected.status()).as("rejected order, body=%s", rejected.raw()).isEqualTo(409);
        UUID rejectedId = UUID.fromString(rejected.body().get("orderId").asText());

        Api.Response conflict = Api.cancelOrder(rejectedId);
        assertThat(conflict.status()).as("cancel of a REJECTED order, body=%s", conflict.raw()).isEqualTo(409);
        assertThat(conflict.contentType()).startsWith("application/problem+json");
        assertThat(conflict.body().get("type").asText()).isEqualTo("urn:msa-v0:problem:order-not-cancellable");
        assertThat(conflict.body().get("orderStatus").asText()).isEqualTo("REJECTED");
        assertThat(Api.get("/api/orders/" + rejectedId).body().get("status").asText()).isEqualTo("REJECTED");
        assertThat(Api.stock()).as("stock unchanged").isEqualTo(before);

        Api.Response releaseViaGateway = Api.postEmpty("/api/reservations/" + UUID.randomUUID() + "/release");
        assertThat(releaseViaGateway.status()).as("internal release API must not be reachable via the gateway")
                .isEqualTo(403);
    }

    private static UUID confirmedOrder(Map<String, Integer> items) {
        Api.Response created = Api.createOrder(items);
        assertThat(created.status()).as("POST /api/orders, body=%s", created.raw()).isEqualTo(201);
        return UUID.fromString(created.body().get("orderId").asText());
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new java.util.HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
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
