package com.example.notifications;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;
import com.example.notifications.messaging.OrderCancelledListener;
import com.example.notifications.messaging.OrderCreatedListener;
import com.example.notifications.messaging.OrderCreatedV2Listener;

/**
 * Exactly one ORDER_CONFIRMED notification per order, whichever of order.created.v1 / v2 arrives first, with
 * redeliveries and concurrent processing: the real (unchanged) v1 listener, the v2 listener and the repository against a
 * real PostgreSQL with the real Flyway migrations. Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
class ConfirmationNotificationPostgresTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12-alpine3.24");

    static JdbcClient jdbc;

    NotificationRepository repository;
    OrderCreatedListener v1Listener;
    OrderCreatedV2Listener v2Listener;
    OrderCancelledListener cancelledListener;

    @BeforeAll
    static void migrate() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(postgres.getJdbcUrl());
        ds.setUser(postgres.getUsername());
        ds.setPassword(postgres.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = JdbcClient.create(ds);
    }

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM notifications").update();
        repository = new NotificationRepository(jdbc);
        JsonMapper json = JsonMapper.builder().build();
        v1Listener = new OrderCreatedListener(repository, json);
        v2Listener = new OrderCreatedV2Listener(repository, json);
        cancelledListener = new OrderCancelledListener(repository, json);
    }

    /** One confirmation as Orders publishes it: same order, two distinct event IDs. */
    record Confirmation(UUID orderId, UUID v1EventId, UUID v2EventId, String option) {
        static Confirmation of(String option) {
            return new Confirmation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), option);
        }

        Message v1() {
            return message("""
                    {"eventId":"%s","eventType":"order.created","eventVersion":1,"occurredAt":"2026-12-15T10:15:30Z",
                     "producer":"orders","data":{"orderId":"%s","status":"CONFIRMED","createdAt":"2026-12-15T10:15:29Z",
                     "items":[{"sku":"KB-001","quantity":2},{"sku":"MS-002","quantity":1}]}}""".formatted(v1EventId, orderId));
        }

        Message v2() {
            return message("""
                    {"eventId":"%s","eventType":"order.created","eventVersion":2,"occurredAt":"2026-12-15T10:15:30Z",
                     "producer":"orders","data":{"orderId":"%s","status":"CONFIRMED","createdAt":"2026-12-15T10:15:29Z",
                     "items":[{"sku":"KB-001","quantity":2},{"sku":"MS-002","quantity":1}],"deliveryOption":"%s"}}"""
                    .formatted(v2EventId, orderId, option));
        }

        String label() {
            return option.equals("EXPRESS") ? "Express" : "Standard";
        }
    }

    static Message message(String body) {
        MessageProperties props = new MessageProperties();
        props.setContentType("application/json");
        return new Message(body.getBytes(StandardCharsets.UTF_8), props);
    }

    List<Notification> confirmations(UUID orderId) {
        return repository.findByOrderId(orderId).stream().filter(n -> n.type().equals("ORDER_CONFIRMED")).toList();
    }

    Notification single(UUID orderId) {
        List<Notification> all = confirmations(orderId);
        assertThat(all).as("ORDER_CONFIRMED notifications of %s", orderId).hasSize(1);
        return all.get(0);
    }

    void assertEnriched(Notification n, Confirmation c) {
        assertThat(n.deliveryOption()).isEqualTo(c.option());
        assertThat(n.message()).isEqualTo("Order " + c.orderId() + " confirmed: 2 item(s), 3 unit(s) reserved. Delivery: "
                + c.label() + ".");
    }

    @Test
    void onlyV1FromAnOlderProducerGivesOneNormalConfirmation() {
        Confirmation c = Confirmation.of("EXPRESS");
        v1Listener.onOrderCreated(c.v1());
        v1Listener.onOrderCreated(c.v1()); // redelivery

        Notification n = single(c.orderId());
        assertThat(n.eventId()).isEqualTo(c.v1EventId());
        assertThat(n.deliveryOption()).isNull();
        assertThat(n.message()).isEqualTo("Order " + c.orderId() + " confirmed: 2 item(s), 3 unit(s) reserved.");
    }

    @Test
    void v1ThenV2EnrichesTheSameRecord() {
        for (String option : List.of("STANDARD", "EXPRESS")) {
            Confirmation c = Confirmation.of(option);
            v1Listener.onOrderCreated(c.v1());
            Notification before = single(c.orderId());

            v2Listener.onOrderCreated(c.v2());

            Notification after = single(c.orderId());
            assertThat(after.id()).as("same notification identity").isEqualTo(before.id());
            assertThat(after.eventId()).isEqualTo(c.v1EventId());
            assertThat(after.createdAt()).isEqualTo(before.createdAt());
            assertEnriched(after, c);

            // v2 redelivered, then v1 redelivered: still the same single enriched record.
            v2Listener.onOrderCreated(c.v2());
            v1Listener.onOrderCreated(c.v1());
            assertThat(single(c.orderId())).isEqualTo(after);
        }
    }

    @Test
    void v2ThenV1KeepsTheDeliveryOption() {
        for (String option : List.of("STANDARD", "EXPRESS")) {
            Confirmation c = Confirmation.of(option);
            v2Listener.onOrderCreated(c.v2());
            Notification first = single(c.orderId());
            assertThat(first.eventId()).isEqualTo(c.v2EventId());
            assertEnriched(first, c);

            v1Listener.onOrderCreated(c.v1());
            assertThat(single(c.orderId())).as("v1 after v2 changes nothing").isEqualTo(first);

            v2Listener.onOrderCreated(c.v2()); // redelivery
            v1Listener.onOrderCreated(c.v1()); // redelivery
            assertThat(single(c.orderId())).isEqualTo(first);
        }
    }

    @Test
    void concurrentV1AndV2ProcessingAlwaysEndsWithOneEnrichedRecord() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Confirmation> confirmations = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                Confirmation c = Confirmation.of(i % 2 == 0 ? "EXPRESS" : "STANDARD");
                confirmations.add(c);
                // v1, v2 and a redelivery of each, released at the same instant.
                CyclicBarrier start = new CyclicBarrier(4);
                List<Callable<Void>> calls = List.of(
                        () -> { start.await(); v1Listener.onOrderCreated(c.v1()); return null; },
                        () -> { start.await(); v2Listener.onOrderCreated(c.v2()); return null; },
                        () -> { start.await(); v1Listener.onOrderCreated(c.v1()); return null; },
                        () -> { start.await(); v2Listener.onOrderCreated(c.v2()); return null; });
                for (Future<Void> f : pool.invokeAll(calls)) {
                    f.get(); // no exception (e.g. unique violation) in any interleaving
                }
            }
            for (Confirmation c : confirmations) {
                assertEnriched(single(c.orderId()), c);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cancellationStaysASeparateSingleNotification() {
        Confirmation c = Confirmation.of("EXPRESS");
        v2Listener.onOrderCreated(c.v2());
        v1Listener.onOrderCreated(c.v1());
        Message cancelled = message("""
                {"eventId":"%s","eventType":"order.cancelled","eventVersion":1,"occurredAt":"2026-12-15T11:00:00Z",
                 "producer":"orders","data":{"orderId":"%s","status":"CANCELLED",
                 "items":[{"sku":"KB-001","quantity":2},{"sku":"MS-002","quantity":1}]}}""".formatted(UUID.randomUUID(), c.orderId()));
        cancelledListener.onOrderCancelled(cancelled);
        cancelledListener.onOrderCancelled(cancelled);

        assertThat(repository.findByOrderId(c.orderId())).extracting(Notification::type)
                .containsExactlyInAnyOrder("ORDER_CONFIRMED", "ORDER_CANCELLED");
        assertEnriched(single(c.orderId()), c);
    }
}
