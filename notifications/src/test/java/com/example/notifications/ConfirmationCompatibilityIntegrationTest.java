package com.example.notifications;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;
import com.example.notifications.messaging.OrderCreatedListener;
import com.example.notifications.messaging.OrderCreatedV2Listener;

/**
 * order.created v1 and v2 for the same order, through the real listeners into a real PostgreSQL (all migrations):
 * exactly one ORDER_CONFIRMED per order, whatever the arrival order, duplicates or concurrency.
 * The RabbitMQ containers are not started; the listener methods are called directly. Skipped without Docker.
 */
@SpringBootTest(properties = "spring.rabbitmq.listener.simple.auto-startup=false")
@Testcontainers(disabledWithoutDocker = true)
class ConfirmationCompatibilityIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12-alpine3.24");

    @Autowired
    OrderCreatedListener v1Listener;

    @Autowired
    OrderCreatedV2Listener v2Listener;

    @Autowired
    NotificationRepository repository;

    /** The v1 and v2 confirmations Orders publishes for one order: same order and data, different event IDs. */
    private record Pair(UUID orderId, UUID v1EventId, UUID v2EventId, String v1, String v2) {
        static Pair of(String deliveryOption) {
            UUID orderId = UUID.randomUUID();
            UUID v1Id = UUID.randomUUID();
            UUID v2Id = UUID.randomUUID();
            String data = """
                    "orderId":"%s","status":"CONFIRMED","createdAt":"2026-12-15T10:15:30.101234Z",
                    "items":[{"sku":"KB-001","quantity":2},{"sku":"MS-002","quantity":1}]""".formatted(orderId);
            String envelope = """
                    {"eventId":"%s","eventType":"order.created","eventVersion":%d,
                     "occurredAt":"2026-12-15T10:15:30.121234Z","producer":"orders","data":{%s}}""";
            return new Pair(orderId, v1Id, v2Id,
                    envelope.formatted(v1Id, 1, data),
                    envelope.formatted(v2Id, 2, data + ",\"deliveryOption\":\"" + deliveryOption + "\""));
        }
    }

    private void v1(Pair p) {
        v1Listener.onOrderCreated(message(p.v1()));
    }

    private void v2(Pair p) {
        v2Listener.onOrderCreatedV2(message(p.v2()));
    }

    private Notification onlyConfirmation(UUID orderId) {
        List<Notification> all = repository.findByOrderId(orderId);
        assertThat(all).as("notifications of order %s", orderId).hasSize(1);
        assertThat(all.get(0).type()).isEqualTo("ORDER_CONFIRMED");
        return all.get(0);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"STANDARD, Standard", "EXPRESS, Express"})
    void v1FirstCreatesTheConfirmationAndV2EnrichesThatSameRecord(String option, String label) {
        Pair p = Pair.of(option);

        v1(p);
        Notification plain = onlyConfirmation(p.orderId());
        assertThat(plain.deliveryOption()).isNull();
        assertThat(plain.eventId()).isEqualTo(p.v1EventId());
        assertThat(plain.message()).isEqualTo("Order " + p.orderId() + " confirmed: 2 item(s), 3 unit(s) reserved.");

        v2(p);
        Notification enriched = onlyConfirmation(p.orderId());
        assertThat(enriched.id()).as("same notification identity").isEqualTo(plain.id());
        assertThat(enriched.eventId()).isEqualTo(plain.eventId());
        assertThat(enriched.createdAt()).isEqualTo(plain.createdAt());
        assertThat(enriched.eventOccurredAt()).isEqualTo(plain.eventOccurredAt());
        assertThat(enriched.deliveryOption()).isEqualTo(option);
        assertThat(enriched.message()).isEqualTo("Order " + p.orderId() + " confirmed: 2 item(s), 3 unit(s) reserved."
                + " Delivery: " + label + ".");

        // Re-deliveries of either version leave the single enriched record exactly as it is.
        v2(p);
        v1(p);
        v2(p);
        assertThat(onlyConfirmation(p.orderId())).isEqualTo(enriched);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"STANDARD, Standard", "EXPRESS, Express"})
    void v2FirstCreatesTheEnrichedConfirmationAndALaterV1KeepsIt(String option, String label) {
        Pair p = Pair.of(option);

        v2(p);
        Notification enriched = onlyConfirmation(p.orderId());
        assertThat(enriched.eventId()).isEqualTo(p.v2EventId());
        assertThat(enriched.deliveryOption()).isEqualTo(option);
        assertThat(enriched.message()).endsWith("Delivery: " + label + ".");

        v1(p);
        assertThat(onlyConfirmation(p.orderId())).as("v1 after v2 changes nothing").isEqualTo(enriched);
        v2(p);
        assertThat(onlyConfirmation(p.orderId())).as("v2 re-delivery").isEqualTo(enriched);
        v1(p);
        assertThat(onlyConfirmation(p.orderId())).as("v1 re-delivery").isEqualTo(enriched);
    }

    @Test
    void onlyV1FromAnOlderProducerGivesOneConfirmationWithoutDeliveryOption() {
        Pair p = Pair.of("EXPRESS");

        v1(p);
        v1(p); // at-least-once

        Notification n = onlyConfirmation(p.orderId());
        assertThat(n.deliveryOption()).isNull();
        assertThat(n.message()).doesNotContain("Delivery");
    }

    @Test
    void cancellationNotificationIsUnaffected() {
        Pair p = Pair.of("EXPRESS");
        v1(p);
        repository.insertIfAbsent(new Notification(UUID.randomUUID(), p.orderId(), UUID.randomUUID(), "ORDER_CANCELLED",
                "IN_APP", "cancelled", java.time.Instant.now(), java.time.Instant.now()));
        v2(p);

        assertThat(repository.findByOrderId(p.orderId())).extracting(Notification::type, Notification::deliveryOption)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("ORDER_CONFIRMED", "EXPRESS"),
                        org.assertj.core.groups.Tuple.tuple("ORDER_CANCELLED", null));
    }

    @Test
    void v1AndV2ProcessedConcurrentlyEndInOneEnrichedConfirmation() throws Exception {
        List<Pair> pairs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            pairs.add(Pair.of(i % 2 == 0 ? "EXPRESS" : "STANDARD"));
        }
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Pair p : pairs) {
                CountDownLatch start = new CountDownLatch(1);
                // v1, v2 and a v2 re-delivery for the same order, released at the same moment.
                futures.add(pool.submit(() -> { start.await(); v1(p); return null; }));
                futures.add(pool.submit(() -> { start.await(); v2(p); return null; }));
                futures.add(pool.submit(() -> { start.await(); v1(p); return null; }));
                start.countDown();
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        for (int i = 0; i < pairs.size(); i++) {
            Pair p = pairs.get(i);
            Notification n = onlyConfirmation(p.orderId());
            String option = i % 2 == 0 ? "EXPRESS" : "STANDARD";
            assertThat(n.deliveryOption()).as("order %s", p.orderId()).isEqualTo(option);
            assertThat(n.message()).endsWith("Delivery: " + (i % 2 == 0 ? "Express" : "Standard") + ".");
            assertThat(n.eventId()).isIn(p.v1EventId(), p.v2EventId());
        }
    }

    private static Message message(String body) {
        MessageProperties props = new MessageProperties();
        props.setContentType("application/json");
        return new Message(body.getBytes(StandardCharsets.UTF_8), props);
    }
}
