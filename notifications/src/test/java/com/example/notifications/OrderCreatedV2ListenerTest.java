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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.json.JsonMapper;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;
import com.example.notifications.messaging.OrderCreatedV2Listener;

/** Consumer-side contract test for order.created.v2: the checked-in example is accepted; invalid input is rejected. */
class OrderCreatedV2ListenerTest {

    private static final Path EVENTS = Path.of("..", "contracts", "events");

    private NotificationRepository repository;
    private OrderCreatedV2Listener listener;
    private String example;

    @BeforeEach
    void setUp() throws Exception {
        repository = mock(NotificationRepository.class);
        when(repository.upsertConfirmationWithDeliveryOption(any())).thenReturn(true);
        listener = new OrderCreatedV2Listener(repository, JsonMapper.builder().build());
        example = Files.readString(EVENTS.resolve("order-created.v2.example.json"));
    }

    @ParameterizedTest
    @CsvSource({"EXPRESS, Express", "STANDARD, Standard"})
    void storesOrEnrichesTheConfirmationWithTheDeliveryOption(String option, String label) {
        listener.onOrderCreated(message(example.replace("\"EXPRESS\"", "\"" + option + "\"")));

        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(repository).upsertConfirmationWithDeliveryOption(captor.capture());
        Notification n = captor.getValue();
        assertThat(n.orderId()).isEqualTo(UUID.fromString("0b9e7d52-8c4f-4e1a-b7d3-5f2a6c9e1d84"));
        assertThat(n.eventId()).isEqualTo(UUID.fromString("6f1c2a8e-3b0d-4f61-9a55-0c2d7e9b4a11"));
        assertThat(n.type()).isEqualTo("ORDER_CONFIRMED");
        assertThat(n.deliveryOption()).isEqualTo(option);
        assertThat(n.message()).isEqualTo("Order 0b9e7d52-8c4f-4e1a-b7d3-5f2a6c9e1d84 confirmed: 1 item(s), 1 unit(s) reserved. "
                + "Delivery: " + label + ".");
    }

    @Test
    void rejectsV1PayloadsWithoutRequeue() throws Exception {
        String v1 = Files.readString(EVENTS.resolve("order-created.v1.example.json"));
        assertThatThrownBy(() -> listener.onOrderCreated(message(v1))).isInstanceOf(AmqpRejectAndDontRequeueException.class);
        verify(repository, never()).upsertConfirmationWithDeliveryOption(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"OVERNIGHT\"", "\"express\"", "null"})
    void rejectsMissingOrUnknownDeliveryOptionWithoutRequeue(String option) {
        String bad = example.replace("\"EXPRESS\"", option);
        assertThatThrownBy(() -> listener.onOrderCreated(message(bad))).isInstanceOf(AmqpRejectAndDontRequeueException.class);
        verify(repository, never()).upsertConfirmationWithDeliveryOption(any());
    }

    @Test
    void rejectsOtherVersionsAndUnreadablePayloadsWithoutRequeue() {
        assertThatThrownBy(() -> listener.onOrderCreated(message(example.replace("\"eventVersion\": 2", "\"eventVersion\": 3"))))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        assertThatThrownBy(() -> listener.onOrderCreated(message("{not json")))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        verify(repository, never()).upsertConfirmationWithDeliveryOption(any());
    }

    static Message message(String body) {
        MessageProperties props = new MessageProperties();
        props.setContentType("application/json");
        return new Message(body.getBytes(StandardCharsets.UTF_8), props);
    }
}
