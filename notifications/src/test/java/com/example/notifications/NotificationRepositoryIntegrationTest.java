package com.example.notifications;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;

/**
 * De-duplication against a real PostgreSQL with the Flyway migrations applied. Skipped when Docker is not available.
 * RabbitMQ listeners are not started (no broker is needed to test the repository).
 */
@SpringBootTest(properties = "spring.rabbitmq.listener.simple.auto-startup=false")
@Testcontainers(disabledWithoutDocker = true)
class NotificationRepositoryIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12-alpine3.24");

    @Autowired
    NotificationRepository repository;

    private static Notification notification(UUID orderId, UUID eventId, String type) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return new Notification(UUID.randomUUID(), orderId, eventId, type, "IN_APP", type + " " + orderId, now, now);
    }

    @Test
    void redeliveredEventIdCreatesNoSecondNotification() {
        UUID orderId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        assertThat(repository.insertIfAbsent(notification(orderId, eventId, "ORDER_CANCELLED"))).isTrue();
        assertThat(repository.insertIfAbsent(notification(orderId, eventId, "ORDER_CANCELLED"))).isFalse();

        assertThat(repository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void anOrderKeepsItsConfirmationAndGetsAtMostOneCancellationNotification() {
        UUID orderId = UUID.randomUUID();

        assertThat(repository.insertIfAbsent(notification(orderId, UUID.randomUUID(), "ORDER_CONFIRMED"))).isTrue();
        assertThat(repository.insertIfAbsent(notification(orderId, UUID.randomUUID(), "ORDER_CANCELLED"))).isTrue();
        assertThat(repository.insertIfAbsent(notification(orderId, UUID.randomUUID(), "ORDER_CANCELLED")))
                .as("a second cancellation event for the same order").isFalse();

        assertThat(repository.findByOrderId(orderId)).extracting(Notification::type)
                .containsExactly("ORDER_CONFIRMED", "ORDER_CANCELLED");
    }
}
