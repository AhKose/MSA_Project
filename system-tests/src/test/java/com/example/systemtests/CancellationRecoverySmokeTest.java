package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Full cancellation recovers on its own from the two Inventory failure modes, against the running stack:
 * <ul>
 *   <li>Inventory unavailable ({@code docker compose stop inventory}), including an Orders restart meanwhile;</li>
 *   <li>Inventory applies the release but its answer is lost: Orders talks to Inventory through the
 *       {@code inventory-faults} proxy (compose profile "faults"), selected with the configurable Inventory base URL.</li>
 * </ul>
 * Every test restores the normal stack afterwards (Inventory running, Orders on {@code http://inventory:8080},
 * fault proxy removed).
 */
@Tag("smoke")
class CancellationRecoverySmokeTest {

    static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(Math.max(60, Env.ASYNC_TIMEOUT.toSeconds()));
    static final String KEYBOARD = "KB-001";
    static final String MOUSE = "MS-002";
    static final String HUB = "HB-004";

    private CancelledEventProbe events;

    @BeforeEach
    void setUp() {
        Compose.loadDemoData();
        events = CancelledEventProbe.open();
    }

    @AfterEach
    void restoreStack() {
        try {
            Compose.startAndWaitNoDeps("inventory");
            Compose.pointOrdersAtInventory(null);
            Compose.removeFaultProxy();
        } finally {
            events.close();
        }
    }

    @Test
    @DisplayName("Inventory unavailable: 202 CANCELLATION_PENDING, survives an Orders restart, completes once Inventory is back")
    void recoversFromUnavailableInventory() {
        UUID orderId = Api.confirmedOrder(OrderCancellationSmokeTest.ordered(KEYBOARD, 2, MOUSE, 1));
        JsonNode confirmation = Api.awaitNotification(orderId);
        JsonNode confirmedOrder = Api.get("/api/orders/" + orderId).body();
        Map<String, Api.Stock> before = Api.stock();

        Compose.stop("inventory");

        Api.Response accepted = Api.cancel(orderId);
        assertThat(accepted.status()).as("cancel while Inventory is down, body=%s", accepted.raw()).isEqualTo(202);
        assertPending(accepted.body(), confirmedOrder);
        assertThat(Api.get("/api/orders/" + orderId).body().get("status").asText()).as("order lookup")
                .isEqualTo("CANCELLATION_PENDING");
        Api.Response retry = Api.cancel(orderId);
        assertThat(retry.status()).as("retry while pending, body=%s", retry.raw()).isEqualTo(202);
        assertPending(retry.body(), confirmedOrder);

        // The accepted cancellation is durable: restart Orders while Inventory is still down.
        Compose.restartNoDeps("orders");
        Api.Response afterRestart = Await.until("Orders answering after restart", () -> {
            Api.Response r = Api.get("/api/orders/" + orderId);
            return r.status() == 200 ? r : null;
        });
        assertThat(afterRestart.body().get("status").asText()).as("status after Orders restart")
                .isEqualTo("CANCELLATION_PENDING");
        assertThat(Api.cancel(orderId).status()).as("retry after restart").isEqualTo(202);
        assertThat(Api.notificationsFor(orderId, "ORDER_CANCELLED")).as("no cancellation notification yet").isEmpty();
        assertThat(events.eventsFor(orderId)).as("no order.cancelled.v1 before the release is confirmed").isEmpty();

        // Inventory comes back; nobody sends another cancel request.
        Compose.startAndWaitNoDeps("inventory");
        JsonNode cancelled = awaitStatus(orderId, "CANCELLED");

        assertExactlyReleasedOnce(before, Map.of(KEYBOARD, 2, MOUSE, 1));
        assertCompletedOnce(orderId, cancelled, confirmation, Map.of(KEYBOARD, 2, MOUSE, 1));
    }

    @Test
    @DisplayName("release applied but its answer lost: 202, stock released once, Orders completes it without a new request")
    void recoversFromALostReleaseResponse() {
        UUID orderId = Api.confirmedOrder(Map.of(HUB, 2));
        JsonNode confirmation = Api.awaitNotification(orderId);
        JsonNode confirmedOrder = Api.get("/api/orders/" + orderId).body();
        Map<String, Api.Stock> before = Api.stock();

        Compose.startFaultProxy();
        Compose.pointOrdersAtInventory("http://inventory-faults:8080");

        Api.Response accepted = Api.cancel(orderId);
        assertThat(accepted.status()).as("cancel with the release answer lost, body=%s", accepted.raw()).isEqualTo(202);
        assertPending(accepted.body(), confirmedOrder);

        // Inventory did apply the release ...
        Await.until("Inventory applied the release", () ->
                "RELEASED".equals(Api.get("/api/reservations/" + orderId).body().path("status").asText()) ? true : null);
        assertExactlyReleasedOnce(before, Map.of(HUB, 2));
        // ... but Orders never saw it: still pending while every retry's answer is lost too.
        Await.sleep(Duration.ofSeconds(4)); // several recovery attempts (each one re-sends the release)
        assertThat(Api.get("/api/orders/" + orderId).body().get("status").asText()).isEqualTo("CANCELLATION_PENDING");
        assertThat(Api.cancel(orderId).status()).as("retry while pending").isEqualTo(202);
        assertExactlyReleasedOnce(before, Map.of(HUB, 2));
        assertThat(events.eventsFor(orderId)).as("no event without a confirmed release").isEmpty();
        assertThat(Api.notificationsFor(orderId, "ORDER_CANCELLED")).isEmpty();

        // Answers get through again (this also restarts Orders); the next retry is confirmed by Inventory.
        Compose.pointOrdersAtInventory(null);
        JsonNode cancelled = awaitStatus(orderId, "CANCELLED");

        assertExactlyReleasedOnce(before, Map.of(HUB, 2));
        assertCompletedOnce(orderId, cancelled, confirmation, Map.of(HUB, 2));
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private static void assertPending(JsonNode body, JsonNode confirmedOrder) {
        assertThat(OrderCancellationSmokeTest.fieldNames(body)).as("existing order response shape")
                .isEqualTo(OrderCancellationSmokeTest.fieldNames(confirmedOrder));
        assertThat(body.get("orderId")).isEqualTo(confirmedOrder.get("orderId"));
        assertThat(body.get("status").asText()).isEqualTo("CANCELLATION_PENDING");
        assertThat(body.get("items")).isEqualTo(confirmedOrder.get("items"));
    }

    private static JsonNode awaitStatus(UUID orderId, String status) {
        return Await.until("order " + orderId + " to become " + status, RECOVERY_TIMEOUT, () -> {
            Api.Response r = Api.get("/api/orders/" + orderId);
            return r.status() == 200 && status.equals(r.body().get("status").asText()) ? r.body() : null;
        });
    }

    /** Stock moved by exactly the order's quantities (as one release), and nothing else moved. */
    private static void assertExactlyReleasedOnce(Map<String, Api.Stock> before, Map<String, Integer> released) {
        Map<String, Api.Stock> now = Api.stock();
        before.forEach((sku, b) -> {
            int q = released.getOrDefault(sku, 0);
            assertThat(now.get(sku)).as("stock of %s (released %s)", sku, q)
                    .isEqualTo(new Api.Stock(b.available() + q, b.reserved() - q));
        });
    }

    private void assertCompletedOnce(UUID orderId, JsonNode cancelled, JsonNode confirmation,
                                     Map<String, Integer> released) {
        // A request after completion: 200 with the cancelled order, no change.
        Api.Response again = Api.cancel(orderId);
        assertThat(again.status()).as("cancel after completion, body=%s", again.raw()).isEqualTo(200);
        assertThat(again.body()).isEqualTo(cancelled);

        JsonNode notification = Api.awaitCancellationNotification(orderId);
        assertThat(notification.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(Api.notificationsFor(orderId, "ORDER_CONFIRMED")).as("confirmation kept").containsExactly(confirmation);

        // One logical event, conformant, with the released quantities; a later cancellation is the sentinel.
        UUID sentinel = Api.confirmedOrder(Map.of("LS-006", 1));
        assertThat(Api.cancel(sentinel).status()).as("sentinel cancel").isEqualTo(200);
        events.awaitEventFor(sentinel);
        var mine = events.eventsFor(orderId);
        assertThat(mine).as("order.cancelled.v1 events for %s", orderId).hasSize(1);
        JsonNode payload = mine.get(0).payload();
        assertThat(CancelledEventProbe.schemaViolations(payload)).as("schema violations of %s", payload).isEmpty();
        assertThat(OrderCancellationSmokeTest.quantities(payload.at("/data/items"))).isEqualTo(released);
        var props = mine.get(0).delivery().getProps();
        assertThat(props.getType()).isEqualTo("order.cancelled.v1");
        assertThat(props.getContentType()).isEqualTo("application/json");
        assertThat(props.getMessageId()).isEqualTo(payload.get("eventId").asText());
        assertThat(mine.get(0).delivery().getEnvelope().getRoutingKey()).isEqualTo("order.cancelled.v1");

        Api.awaitCancellationNotification(sentinel);
        assertThat(Api.notificationsFor(orderId, "ORDER_CANCELLED")).as("one cancellation notification").hasSize(1);
    }
}
