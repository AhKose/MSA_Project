package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.orders.domain.CancellationRecoveryJob;
import com.example.orders.domain.CancellationRepository;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderCancellationService;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderStatus;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.InventoryUnavailableException;

/**
 * Recoverable cancellation against a real PostgreSQL with the Flyway migrations applied (skipped without Docker).
 * Inventory is mocked at its HTTP client; RabbitMQ is not needed. The scheduled jobs are effectively switched off,
 * and the tests drive {@link CancellationRecoveryJob#runOnce()} themselves. Retry delays and the lease are zero,
 * so a failed attempt is due again immediately.
 */
@SpringBootTest(properties = {
        "orders.cancellation.poll-interval-ms=3600000",
        "orders.cancellation.initial-delay-ms=3600000",
        "orders.cancellation.retry-initial-delay=0s",
        "orders.cancellation.retry-max-delay=0s",
        "orders.cancellation.attempt-lease=0s",
        "orders.outbox.poll-interval-ms=3600000"})
@Testcontainers(disabledWithoutDocker = true)
class CancellationRecoveryIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12-alpine3.24");

    @MockitoBean
    InventoryClient inventory;

    @MockitoBean
    RabbitTemplate rabbit;

    @Autowired
    OrderCancellationService service;

    @Autowired
    CancellationRecoveryJob job;

    @Autowired
    OrderRepository orders;

    @Autowired
    CancellationRepository cancellations;

    @Autowired
    JdbcClient jdbc;

    private static final List<Order.OrderLine> LINES =
            List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1));

    @BeforeEach
    void finishLeftovers() {
        // Earlier tests leave no due rows behind; make sure of it so runOnce() counts only this test's orders.
        jdbc.sql("UPDATE order_cancellations SET completed_at = now() WHERE completed_at IS NULL").update();
        reset(inventory);
    }

    private UUID confirmedOrder() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        orders.insertPending(id, LINES, null, now);
        orders.updateStatus(id, OrderStatus.CONFIRMED, null, now);
        return id;
    }

    private List<String> cancelledEvents(UUID orderId) {
        return jdbc.sql("SELECT payload::text FROM outbox WHERE aggregate_id = ? AND routing_key = 'order.cancelled.v1'")
                .param(orderId).query(String.class).list();
    }

    @Test
    void unavailableInventoryKeepsTheCancellationPendingUntilAReleaseIsConfirmed() {
        UUID id = confirmedOrder();
        when(inventory.release(id))
                .thenThrow(new InventoryUnavailableException("Inventory could not be reached", null))
                .thenThrow(new InventoryUnavailableException("Inventory answered 503", null))
                .thenReturn(LINES);

        Order accepted = service.cancel(id);

        assertThat(accepted.status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        assertThat(orders.findById(id)).get().extracting(Order::status).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        assertThat(cancellations.find(id)).get().satisfies(c -> {
            assertThat(c.attempts()).isEqualTo(1);
            assertThat(c.lastError()).contains("could not be reached");
            assertThat(c.completedAt()).isNull();
        });
        assertThat(cancelledEvents(id)).as("no event before Inventory confirmed the release").isEmpty();
        assertThat(service.cancel(id).status()).as("retry while pending").isEqualTo(OrderStatus.CANCELLATION_PENDING);

        assertThat(job.runOnce()).isEqualTo(1);
        assertThat(orders.findById(id)).get().extracting(Order::status).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        assertThat(cancelledEvents(id)).isEmpty();

        assertThat(job.runOnce()).isEqualTo(1);
        Order cancelled = orders.findById(id).orElseThrow();
        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancellations.find(id)).get().satisfies(c -> {
            assertThat(c.attempts()).isEqualTo(3);
            assertThat(c.completedAt()).isEqualTo(cancelled.updatedAt());
        });
        List<String> events = cancelledEvents(id);
        assertThat(events).hasSize(1);
        assertThat(events.get(0)).contains("\"orderId\": \"" + id + "\"", "\"status\": \"CANCELLED\"",
                "\"occurredAt\": \"" + cancelled.updatedAt() + "\"");

        // Done: nothing is due any more, and another request gives the cancelled order without asking Inventory.
        assertThat(job.runOnce()).isZero();
        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLED);
        verify(inventory, times(3)).release(id);
        assertThat(cancelledEvents(id)).hasSize(1);
    }

    @Test
    void pendingCancellationLeftByAStoppedProcessIsCompletedFromTheDatabase() {
        // The state a crash leaves right after the cancellation was accepted, before any release attempt.
        UUID id = confirmedOrder();
        Instant then = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MICROS);
        orders.updateStatus(id, OrderStatus.CANCELLATION_PENDING, null, then);
        cancellations.insert(id, then, then);
        when(inventory.release(id)).thenReturn(LINES);

        assertThat(job.runOnce()).isEqualTo(1);

        assertThat(orders.findById(id)).get().extracting(Order::status).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelledEvents(id)).hasSize(1);
    }

    @Test
    void claimedAttemptIsLeasedAndNotClaimedTwice() {
        UUID id = confirmedOrder();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        orders.updateStatus(id, OrderStatus.CANCELLATION_PENDING, null, now);
        cancellations.insert(id, now, now);

        assertThat(cancellations.claimDue(now, now.plusSeconds(30), 10)).containsExactly(id);
        assertThat(cancellations.claimDue(now.plusSeconds(1), now.plusSeconds(31), 10)).as("during the lease").isEmpty();
        assertThat(cancellations.claimDue(now.plusSeconds(31), now.plusSeconds(61), 10)).as("after the lease")
                .containsExactly(id);
    }

    @Test
    void backoffGrowsAndIsCapped() {
        UUID id = confirmedOrder();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        cancellations.insert(id, now, now);

        List<Long> delays = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            cancellations.recordFailure(id, "down", now, java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(10));
            Instant next = jdbc.sql("SELECT next_attempt_at FROM order_cancellations WHERE order_id = ?")
                    .param(id).query(Timestamp.class).single().toInstant();
            delays.add(java.time.Duration.between(now, next).toSeconds());
        }
        assertThat(delays).containsExactly(1L, 2L, 4L, 8L, 10L, 10L);
        assertThat(cancellations.find(id)).get().extracting(CancellationRepository.Cancellation::attempts).isEqualTo(6);
    }

    @Test
    void concurrentRequestsAndRecoveryRunsProduceOneCancellationEvent() throws Exception {
        UUID id = confirmedOrder();
        // Inventory's release is idempotent: every call answers with the same released lines.
        when(inventory.release(any())).thenAnswer(inv -> {
            Thread.sleep(20);
            return LINES;
        });

        List<Callable<Object>> calls = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            calls.add(() -> service.cancel(id));
            calls.add(() -> job.runOnce());
        }
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            for (Future<Object> f : pool.invokeAll(calls)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        job.runOnce(); // whatever was left pending by the race

        assertThat(orders.findById(id)).get().extracting(Order::status).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelledEvents(id)).as("one logical cancellation event").hasSize(1);
        assertThat(jdbc.sql("SELECT count(*) FROM order_cancellations WHERE order_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(1);
    }
}
