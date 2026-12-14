package com.example.notifications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.json.JsonMapper;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;
import com.example.notifications.messaging.OrderCancelledListener;

/** Consumer-side contract test: the checked-in order.cancelled v1 example payload must be accepted. */
class OrderCancelledListenerTest {

    private static final Path EXAMPLE = Path.of("..", "contracts", "events", "order-cancelled.v1.example.json");

    private NotificationRepository repository;
    private OrderCancelledListener listener;

    @BeforeEach
    void setUp() {
        repository = mock(NotificationRepository.class);
        when(repository.insertIfAbsent(any())).thenReturn(true);
        listener = new OrderCancelledListener(repository, JsonMapper.builder().build());
    }

    @Test
    void storesCancellationNotificationForCheckedInExamplePayload() throws Exception {
        listener.onOrderCancelled(message(Files.readString(EXAMPLE)));

        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(repository).insertIfAbsent(captor.capture());
        Notification n = captor.getValue();
        assertThat(n.orderId()).isEqualTo(UUID.fromString("a15315a7-fa2b-4072-83c9-5935d82a2677"));
        assertThat(n.eventId()).isEqualTo(UUID.fromString("71ea4d8a-d055-4e28-834e-6a64b120fa26"));
        assertThat(n.type()).isEqualTo("ORDER_CANCELLED");
        assertThat(n.channel()).isEqualTo("IN_APP");
        assertThat(n.eventOccurredAt()).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"));
        assertThat(n.message()).contains("a15315a7-fa2b-4072-83c9-5935d82a2677").contains("2 item(s), 3 unit(s) released");
    }

    @Test
    void redeliveryOfTheSameEventIsHandedToTheIdempotentInsert() throws Exception {
        when(repository.insertIfAbsent(any())).thenReturn(true, false);
        String example = Files.readString(EXAMPLE);

        listener.onOrderCancelled(message(example));
        listener.onOrderCancelled(message(example)); // duplicate: ignored by the repository, no exception, acked

        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(2)).insertIfAbsent(captor.capture());
        assertThat(captor.getAllValues()).extracting(Notification::eventId).containsOnly(
                UUID.fromString("71ea4d8a-d055-4e28-834e-6a64b120fa26"));
    }

    @Test
    void rejectsOtherVersionsAndTypesWithoutRequeue() throws Exception {
        String example = Files.readString(EXAMPLE);
        for (String wrong : new String[] {
                example.replace("\"eventVersion\": 1", "\"eventVersion\": 2"),
                example.replace("\"order.cancelled\"", "\"order.created\""),
                example.replace("\"orderId\"", "\"orderID\"")}) {
            assertThatThrownBy(() -> listener.onOrderCancelled(message(wrong)))
                    .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        }
        verify(repository, never()).insertIfAbsent(any());
    }

    @Test
    void rejectsUnreadablePayloadWithoutRequeue() {
        assertThatThrownBy(() -> listener.onOrderCancelled(message("{not json")))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    private static Message message(String body) {
        MessageProperties props = new MessageProperties();
        props.setContentType("application/json");
        return new Message(body.getBytes(StandardCharsets.UTF_8), props);
    }
}
