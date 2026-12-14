package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Full cancellation through the public gateway: {@code POST /api/orders/{orderId}/cancel}.
 * Stock assertions are relative to values read right before each action, so the suite can be repeated.
 */
@Tag("smoke")
class OrderCancellationSmokeTest {

    static final String KEYBOARD = "KB-001";
    static final String MOUSE = "MS-002";
    static final String HUB = "HB-004";

    @BeforeEach
    void freshDemoData() {
        Compose.loadDemoData();
    }

    @Test
    @DisplayName("cancel a confirmed order: 200 CANCELLED, exact stock restored, other reservations untouched, one ORDER_CANCELLED notification")
    void cancelConfirmedOrder() {
        UUID other = Api.confirmedOrder(Map.of(KEYBOARD, 1));
        UUID orderId = Api.confirmedOrder(ordered(KEYBOARD, 2, MOUSE, 1));
        JsonNode confirmation = Api.awaitNotification(orderId);
        JsonNode before = Api.get("/api/orders/" + orderId).body();
        Map<String, Api.Stock> stockBefore = Api.stock();

        Api.Response cancelled = Api.cancel(orderId);

        assertThat(cancelled.status()).as("POST cancel, body=%s", cancelled.raw()).isEqualTo(200);
        assertThat(cancelled.contentType()).startsWith("application/json");
        JsonNode body = cancelled.body();
        assertThat(fieldNames(body)).as("existing order response shape").isEqualTo(fieldNames(before));
        assertThat(body.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(body.get("status").asText()).isEqualTo("CANCELLED");
        assertThat(body.get("rejectionReason").isNull()).isTrue();
        assertThat(body.get("createdAt")).isEqualTo(before.get("createdAt"));
        assertThat(body.get("items")).isEqualTo(before.get("items"));

        Api.Response lookup = Api.get("/api/orders/" + orderId);
        assertThat(lookup.status()).isEqualTo(200);
        assertThat(lookup.body()).as("GET after cancel").isEqualTo(body);

        // Inventory released exactly the ordered quantities, on their own SKUs only.
        Map<String, Api.Stock> after = Api.stock();
        assertThat(after.get(KEYBOARD)).as("stock of %s", KEYBOARD).isEqualTo(new Api.Stock(
                stockBefore.get(KEYBOARD).available() + 2, stockBefore.get(KEYBOARD).reserved() - 2));
        assertThat(after.get(MOUSE)).as("stock of %s", MOUSE).isEqualTo(new Api.Stock(
                stockBefore.get(MOUSE).available() + 1, stockBefore.get(MOUSE).reserved() - 1));
        stockBefore.keySet().stream().filter(s -> !s.equals(KEYBOARD) && !s.equals(MOUSE))
                .forEach(s -> assertThat(after.get(s)).as("untouched stock of %s", s).isEqualTo(stockBefore.get(s)));

        Api.Response reservation = Api.get("/api/reservations/" + orderId);
        assertThat(reservation.body().get("status").asText()).as("released reservation").isEqualTo("RELEASED");
        assertThat(quantities(reservation.body().get("items"))).isEqualTo(Map.of(KEYBOARD, 2, MOUSE, 1));
        Api.Response otherReservation = Api.get("/api/reservations/" + other);
        assertThat(otherReservation.body().get("status").asText()).as("other order's reservation").isEqualTo("RESERVED");
        assertThat(Api.get("/api/orders/" + other).body().get("status").asText()).isEqualTo("CONFIRMED");

        JsonNode cancellation = Api.awaitCancellationNotification(orderId);
        assertThat(cancellation.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(cancellation.get("type").asText()).isEqualTo("ORDER_CANCELLED");
        assertThat(Api.notificationsFor(orderId, "ORDER_CONFIRMED")).as("confirmation notification is kept")
                .containsExactly(confirmation);
        assertThat(Api.notificationsFor(other)).as("other order's notifications").allSatisfy(
                n -> assertThat(n.get("type").asText()).isEqualTo("ORDER_CONFIRMED"));
    }

    @Test
    @DisplayName("repeating the cancel request returns the cancelled order and changes nothing")
    void repeatedCancelIsIdempotent() {
        UUID orderId = Api.confirmedOrder(ordered(HUB, 2));
        Api.Response first = Api.cancel(orderId);
        assertThat(first.status()).as("first cancel, body=%s", first.raw()).isEqualTo(200);
        Api.awaitCancellationNotification(orderId);
        Map<String, Api.Stock> stockAfterFirst = Api.stock();

        Api.Response second = Api.cancel(orderId);

        assertThat(second.status()).as("second cancel, body=%s", second.raw()).isEqualTo(200);
        assertThat(second.body()).as("same cancelled order").isEqualTo(first.body());
        assertThat(Api.stock()).as("stock after the repeated cancel").isEqualTo(stockAfterFirst);
        assertNoSecondCancellationNotification(orderId);
    }

    @Test
    @DisplayName("concurrent cancel requests (200 or 202) release the stock once and create one notification")
    void concurrentCancelsReleaseOnce() throws Exception {
        UUID orderId = Api.confirmedOrder(ordered(MOUSE, 3));
        Map<String, Api.Stock> before = Api.stock();

        List<Callable<Api.Response>> calls = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            calls.add(() -> Api.cancel(orderId));
        }
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        List<Api.Response> responses = new ArrayList<>();
        try {
            for (Future<Api.Response> f : pool.invokeAll(calls)) {
                responses.add(f.get());
            }
        } finally {
            pool.shutdownNow();
        }

        // The request that wins completes it (200). Requests that arrive while it is pending get 202.
        assertThat(responses).as("all concurrent cancels").allSatisfy(r -> {
            assertThat(r.status()).as("status, body=%s", r.raw()).isIn(200, 202);
            assertThat(r.body().get("status").asText()).isEqualTo(r.status() == 200 ? "CANCELLED" : "CANCELLATION_PENDING");
        });
        assertThat(responses).as("the winning request").anyMatch(r -> r.status() == 200);
        Await.until("order " + orderId + " CANCELLED", () ->
                "CANCELLED".equals(Api.get("/api/orders/" + orderId).body().get("status").asText()) ? true : null);
        assertThat(Api.stock().get(MOUSE)).as("stock of %s released exactly once", MOUSE).isEqualTo(
                new Api.Stock(before.get(MOUSE).available() + 3, before.get(MOUSE).reserved() - 3));
        Api.awaitCancellationNotification(orderId);
        assertNoSecondCancellationNotification(orderId);
    }

    @Test
    @DisplayName("unknown order -> 404, never confirmed order -> 409, malformed ID -> 400; nothing changes")
    void ordersThatCannotBeCancelled() {
        Map<String, Api.Stock> before = Api.stock();

        Api.Response unknown = Api.cancel(UUID.randomUUID());
        assertThat(unknown.status()).as("unknown order, body=%s", unknown.raw()).isEqualTo(404);
        assertThat(unknown.contentType()).startsWith("application/problem+json");
        assertThat(unknown.body().get("type").asText()).isEqualTo("urn:msa-v0:problem:not-found");

        int tooMany = before.get("CB-005").available() + 1;
        Api.Response rejected = Api.createOrder(Map.of("CB-005", tooMany));
        assertThat(rejected.status()).as("rejected order, body=%s", rejected.raw()).isEqualTo(409);
        UUID rejectedId = UUID.fromString(rejected.body().get("orderId").asText());

        Api.Response notConfirmed = Api.cancel(rejectedId);
        assertThat(notConfirmed.status()).as("cancel a REJECTED order, body=%s", notConfirmed.raw()).isEqualTo(409);
        assertThat(notConfirmed.contentType()).startsWith("application/problem+json");
        assertThat(notConfirmed.body().get("type").asText()).isEqualTo("urn:msa-v0:problem:order-not-cancellable");
        assertThat(notConfirmed.body().get("orderStatus").asText()).isEqualTo("REJECTED");
        assertThat(Api.get("/api/orders/" + rejectedId).body().get("status").asText()).isEqualTo("REJECTED");

        Api.Response malformed = Api.postEmpty("/api/orders/not-a-uuid/cancel");
        assertThat(malformed.status()).as("malformed order ID").isEqualTo(400);

        assertThat(Api.stock()).as("stock after refused cancellations").isEqualTo(before);
        assertThat(Api.notificationsFor(rejectedId)).as("notifications for the rejected order").isEmpty();
    }

    /**
     * Proves absence without a blind sleep: a later cancellation travels through the same outbox, exchange and queue
     * (notifications.order-cancelled.v1, one consumer), so once its notification exists, a second cancellation
     * notification for {@code orderId} would already be visible.
     */
    static void assertNoSecondCancellationNotification(UUID orderId) {
        UUID sentinel = Api.confirmedOrder(Map.of("LS-006", 1));
        assertThat(Api.cancel(sentinel).status()).as("sentinel cancel").isEqualTo(200);
        Api.awaitCancellationNotification(sentinel);
        assertThat(Api.notificationsFor(orderId, "ORDER_CANCELLED")).as("ORDER_CANCELLED notifications of %s", orderId)
                .hasSize(1);
    }

    static Map<String, Integer> ordered(Object... skuQty) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < skuQty.length; i += 2) {
            m.put((String) skuQty[i], (Integer) skuQty[i + 1]);
        }
        return m;
    }

    static Map<String, Integer> quantities(JsonNode items) {
        Map<String, Integer> m = new LinkedHashMap<>();
        items.forEach(i -> m.put(i.get("sku").asText(), i.get("quantity").asInt()));
        return m;
    }

    static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
