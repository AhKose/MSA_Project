package com.example.notifications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import com.example.notifications.messaging.OrderCreatedListener;

/** Consumer-side contract tests for both supported confirmation versions. */
class OrderCreatedListenerTest {

    private NotificationRepository repository;
    private OrderCreatedListener listener;

    @BeforeEach
    void setUp() {
        repository = mock(NotificationRepository.class);
        when(repository.saveConfirmation(any())).thenReturn(true);
        listener = new OrderCreatedListener(repository, JsonMapper.builder().build());
    }

    @Test
    void storesNotificationForCheckedInExamplePayload() throws Exception {
        String example = Files.readString(Path.of("..", "contracts", "events", "order-created.v1.example.json"));

        listener.onOrderCreated(message(example));

        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(repository).saveConfirmation(captor.capture());
        Notification n = captor.getValue();
        assertThat(n.orderId()).isEqualTo(UUID.fromString("0b9e7d52-8c4f-4e1a-b7d3-5f2a6c9e1d84"));
        assertThat(n.eventId()).isEqualTo(UUID.fromString("6f1c2a8e-3b0d-4f61-9a55-0c2d7e9b4a10"));
        assertThat(n.type()).isEqualTo("ORDER_CONFIRMED");
        assertThat(n.message()).contains("2 item(s), 3 unit(s)");
        assertThat(n.deliveryOption()).isNull();
    }

    @Test
    void v2ExampleIncludesTheHumanReadableDeliveryOption() throws Exception {
        String example = Files.readString(Path.of("..", "contracts", "events", "order-created.v2.example.json"));

        listener.onOrderCreated(message(example));

        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(repository).saveConfirmation(captor.capture());
        assertThat(captor.getValue().deliveryOption()).isEqualTo("EXPRESS");
        assertThat(captor.getValue().message()).contains("Express");
    }

    @Test
    void rejectsOtherVersionsWithoutRequeue() throws Exception {
        String v3 = Files.readString(Path.of("..", "contracts", "events", "order-created.v1.example.json"))
                .replace("\"eventVersion\": 1", "\"eventVersion\": 3");

        assertThatThrownBy(() -> listener.onOrderCreated(message(v3)))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        verify(repository, never()).saveConfirmation(any());
    }

    @Test
    void rejectsUnreadablePayloadWithoutRequeue() {
        assertThatThrownBy(() -> listener.onOrderCreated(message("{not json")))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    private static Message message(String body) {
        MessageProperties props = new MessageProperties();
        props.setContentType("application/json");
        return new Message(body.getBytes(StandardCharsets.UTF_8), props);
    }
}
