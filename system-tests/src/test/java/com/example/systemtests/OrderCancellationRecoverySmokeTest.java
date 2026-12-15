package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

@Tag("smoke")
class OrderCancellationRecoverySmokeTest {

    private Map<String, Api.Stock> stockBeforeOrder;
    private UUID orderId;
    private String orderPath;

    @BeforeEach
    void confirmOrder() {
        Compose.loadDemoData();
        stockBeforeOrder = Api.stock();
        var created = Api.createOrder(Map.of("KB-001", 2, "MS-002", 1));
        assertThat(created.status()).isEqualTo(201);
        orderId = UUID.fromString(created.body().path("orderId").asText());
        orderPath = "/api/orders/" + orderId;
        Api.awaitNotification(orderId);
    }

    @Test
    void automaticallyRecoversAnUnreachableInventoryAfterOrdersRestarts() {
        var stockAfterOrder = Api.stock();
        Compose.stop("inventory");
        try {
            assertCancellationPending();
            assertThat(Compose.run(120, "restart", "orders").exitCode()).isZero();
            var reopened = Await.until("Orders lookup after restart", () -> {
                var result = Api.get(orderPath);
                return result.status() == 200 ? result : null;
            });
            assertThat(reopened.body().path("status").asText()).isEqualTo("CANCELLATION_PENDING");
            assertThat(Compose.sql("inventory_svc", "inventory",
                    "SELECT available FROM products WHERE sku = 'KB-001'"))
                    .isEqualTo(String.valueOf(stockAfterOrder.get("KB-001").available()));
            assertThat(cancellationEventCount()).isEqualTo("0");
        } finally {
            Compose.startAndWait("inventory");
        }
        assertCancellationRecovered();
    }

    @Test
    @EnabledIfSystemProperty(named = "inventory.faultProxy", matches = "true")
    void automaticallyRecoversAfterInventoryCommitsButItsResponseIsLost() {
        setDropReleaseResponses(true);
        try {
            assertCancellationPending();
            assertThat(Api.get("/api/reservations/" + orderId).body().path("status").asText()).isEqualTo("RELEASED");
            assertThat(Api.stock()).isEqualTo(stockBeforeOrder);
        } finally {
            setDropReleaseResponses(false);
        }
        assertCancellationRecovered();
    }

    private void assertCancellationPending() {
        var accepted = Api.post(orderPath + "/cancel");
        assertThat(accepted.status()).as("first cancellation: %s", accepted.raw()).isEqualTo(202);
        assertThat(accepted.body().path("status").asText()).isEqualTo("CANCELLATION_PENDING");
        assertThat(Api.get(orderPath).body()).isEqualTo(accepted.body());
        var retry = Api.post(orderPath + "/cancel");
        assertThat(retry.status()).isEqualTo(202);
        assertThat(retry.body()).isEqualTo(accepted.body());
        assertThat(cancellationEventCount()).isEqualTo("0");
        assertThat(Api.notificationsFor(orderId)).hasSize(1);
    }

    private void assertCancellationRecovered() {
        var cancelled = Await.until("automatic cancellation of " + orderId, () -> {
            var result = Api.get(orderPath);
            return result.status() == 200 && result.body().path("status").asText().equals("CANCELLED") ? result : null;
        });
        assertThat(Api.stock()).isEqualTo(stockBeforeOrder);
        var notifications = Await.until("confirmation and cancellation notifications", () -> {
            var records = Api.notificationsFor(orderId);
            return records.size() >= 2 ? records : null;
        });
        assertThat(StreamSupport.stream(notifications.spliterator(), false).map(n -> n.path("type").asText()))
                .containsExactlyInAnyOrder("ORDER_CONFIRMED", "ORDER_CANCELLED");
        assertThat(cancellationEventCount()).isEqualTo("1");
        var retry = Api.post(orderPath + "/cancel");
        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.body()).isEqualTo(cancelled.body());
    }

    private String cancellationEventCount() {
        return Compose.sql("orders_svc", "orders", "SELECT count(*) FROM outbox WHERE aggregate_id = '"
                + orderId + "' AND routing_key = 'order.cancelled.v1'");
    }

    private static void setDropReleaseResponses(boolean drop) {
        String flag = "/tmp/drop-release-responses";
        var result = drop ? Compose.run(60, "exec", "-T", "inventory-fault-proxy", "touch", flag)
                : Compose.run(60, "exec", "-T", "inventory-fault-proxy", "rm", "-f", flag);
        assertThat(result.exitCode()).as("setting test proxy mode: %s", result.output()).isZero();
    }
}
