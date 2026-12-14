package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.domain.CancellationRepository;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderCancellationService;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderStatus;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.InventoryUnavailableException;
import com.example.orders.outbox.OutboxRepository;

/**
 * The cancellation workflow against a real PostgreSQL (same version as Compose) with the real Flyway migrations and
 * repositories; only Inventory is mocked. Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
class CancellationRecoveryPostgresTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12-alpine3.24");

    static PGSimpleDataSource dataSource;
    static JdbcClient jdbc;
    static TransactionTemplate tx;

    static final List<Order.OrderLine> LINES =
            List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1));
    static final Duration FIRST_RETRY = Duration.ofSeconds(7);
    static final Duration INITIAL = Duration.ofSeconds(1);
    static final Duration MAX = Duration.ofSeconds(10);

    OrderRepository orders;
    CancellationRepository cancellations;
    OutboxRepository outbox;
    InventoryClient inventory;

    @BeforeAll
    static void migrate() {
        dataSource = new PGSimpleDataSource();
        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = JdbcClient.create(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @BeforeEach
    void clean() {
        jdbc.sql("DELETE FROM outbox").update();
        jdbc.sql("DELETE FROM order_cancellations").update();
        jdbc.sql("DELETE FROM order_items").update();
        jdbc.sql("DELETE FROM orders").update();
        orders = new OrderRepository(jdbc);
        cancellations = new CancellationRepository(jdbc);
        outbox = new OutboxRepository(jdbc);
        inventory = mock(InventoryClient.class);
    }

    /** A fresh service instance, as after an Orders restart: all state comes from the database. */
    OrderCancellationService service() {
        return new OrderCancellationService(orders, cancellations, outbox, inventory, tx, JsonMapper.builder().build(),
                FIRST_RETRY, Clock.systemUTC());
    }

    UUID confirmedOrder() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        orders.insertPending(id, LINES, null, now);
        orders.updateStatus(id, OrderStatus.CONFIRMED, null, now);
        return id;
    }

    int cancelledEvents(UUID orderId) {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE aggregate_id = ? AND routing_key = 'order.cancelled.v1'")
                .param(orderId).query(Integer.class).single();
    }

    @Test
    void unavailableInventoryKeepsThePendingCancellationDurableUntilARetryAfterRestartCompletesIt() {
        UUID id = confirmedOrder();
        when(inventory.release(id)).thenThrow(new InventoryUnavailableException("Inventory could not be reached", null));

        Instant before = Instant.now();
        Order pending = service().cancel(id);

        assertThat(pending.status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        assertThat(orders.findById(id)).get().extracting(Order::status).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        CancellationRepository.Cancellation row = cancellations.find(id).orElseThrow();
        assertThat(row.attempts()).isEqualTo(1);
        assertThat(row.lastError()).isEqualTo("Inventory could not be reached");
        assertThat(row.completedAt()).isNull();
        assertThat(row.nextAttemptAt()).isAfterOrEqualTo(before.plus(FIRST_RETRY).truncatedTo(ChronoUnit.MICROS));
        assertThat(cancelledEvents(id)).as("no event before Inventory confirmed the release").isZero();
        // A repeated request while pending changes nothing.
        assertThat(service().cancel(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        assertThat(cancellations.find(id).orElseThrow().attempts()).isEqualTo(1);

        // Not due during the first attempt's grace period.
        assertThat(cancellations.claimDue(Instant.now(), 10, INITIAL, MAX)).doesNotContain(id);

        // "After a restart" the recovery claims it; Inventory still down -> stays pending, backoff grows.
        Instant t1 = row.nextAttemptAt().plusMillis(1);
        assertThat(cancellations.claimDue(t1, 10, INITIAL, MAX)).containsExactly(id);
        assertThat(service().attemptRelease(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        CancellationRepository.Cancellation retried = cancellations.find(id).orElseThrow();
        assertThat(retried.attempts()).isEqualTo(2);
        assertThat(retried.nextAttemptAt()).isEqualTo(t1.plus(INITIAL.multipliedBy(2)).truncatedTo(ChronoUnit.MICROS));
        assertThat(cancellations.claimDue(t1, 10, INITIAL, MAX)).as("claimed rows are leased").isEmpty();

        // Inventory is back (or had applied the release but the answer was lost): the idempotent release succeeds.
        doReturn(LINES).when(inventory).release(id);
        Instant t2 = retried.nextAttemptAt().plusMillis(1);
        assertThat(cancellations.claimDue(t2, 10, INITIAL, MAX)).containsExactly(id);
        Order cancelled = service().attemptRelease(id);

        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelledEvents(id)).isEqualTo(1);
        assertThat(cancellations.find(id).orElseThrow().completedAt()).isNotNull();
        assertThat(cancellations.claimDue(t2.plus(Duration.ofHours(1)), 10, INITIAL, MAX)).as("completed rows").isEmpty();
        String payload = jdbc.sql("SELECT payload::text FROM outbox WHERE aggregate_id = ? AND routing_key = 'order.cancelled.v1'")
                .param(id).query(String.class).single();
        tools.jackson.databind.JsonNode event = JsonMapper.builder().build().readTree(payload);
        assertThat(event.get("occurredAt").asString()).as("occurredAt = completion time").isEqualTo(cancelled.updatedAt().toString());
        assertThat(event.at("/data/status").asString()).isEqualTo("CANCELLED");
        assertThat(event.at("/data/items").toString()).isEqualTo("[{\"sku\":\"KB-001\",\"quantity\":2},{\"sku\":\"MS-002\",\"quantity\":1}]");

        // Later requests and stray retries: 200-equivalent, nothing new.
        assertThat(service().cancel(id).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(service().attemptRelease(id).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelledEvents(id)).isEqualTo(1);
    }

    @Test
    void backoffDoublesAndIsCapped() {
        UUID id = confirmedOrder();
        when(inventory.release(id)).thenThrow(new InventoryUnavailableException("down", null));
        service().cancel(id);

        Instant t = cancellations.find(id).orElseThrow().nextAttemptAt();
        List<Duration> delays = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            t = t.plusMillis(1);
            assertThat(cancellations.claimDue(t, 10, INITIAL, MAX)).containsExactly(id);
            Instant next = cancellations.find(id).orElseThrow().nextAttemptAt();
            delays.add(Duration.between(t.truncatedTo(ChronoUnit.MICROS), next));
            t = next;
        }
        assertThat(delays).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8),
                MAX, MAX, MAX);
    }

    @Test
    void concurrentRequestsAndRecoveryAttemptsProduceOneCancellationAndOneEvent() throws Exception {
        UUID id = confirmedOrder();
        when(inventory.release(any())).thenAnswer(inv -> {
            Thread.sleep(50);
            return LINES;
        });
        OrderCancellationService service = service();
        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            List<Callable<Order>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                calls.add(() -> service.cancel(id));
            }
            for (int i = 0; i < 4; i++) {
                calls.add(() -> service.attemptRelease(id));
            }
            for (Future<Order> f : pool.invokeAll(calls)) {
                assertThat(f.get().status()).isIn(OrderStatus.CONFIRMED, OrderStatus.CANCELLATION_PENDING,
                        OrderStatus.CANCELLED);
            }
        } finally {
            pool.shutdownNow();
        }
        // Whatever interleaving happened, at most the recovery is left to finish.
        if (orders.findById(id).orElseThrow().status() == OrderStatus.CANCELLATION_PENDING) {
            service.attemptRelease(id);
        }
        assertThat(orders.findById(id)).get().extracting(Order::status).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelledEvents(id)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM order_cancellations WHERE order_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void rowsLockedByAnotherClaimerAreSkipped() throws Exception {
        when(inventory.release(any())).thenThrow(new InventoryUnavailableException("down", null));
        UUID a = confirmedOrder();
        UUID b = confirmedOrder();
        service().cancel(a);
        service().cancel(b);
        Instant due = Instant.now().plus(Duration.ofMinutes(1));

        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement lock = other.prepareStatement(
                    "SELECT order_id FROM order_cancellations WHERE order_id = ? FOR UPDATE")) {
                lock.setObject(1, a);
                lock.executeQuery().close();
            }
            assertThat(cancellations.claimDue(due, 10, INITIAL, MAX)).containsExactly(b);
            other.rollback();
        }
        assertThat(cancellations.claimDue(due, 10, INITIAL, MAX)).containsExactly(a);
    }
}
