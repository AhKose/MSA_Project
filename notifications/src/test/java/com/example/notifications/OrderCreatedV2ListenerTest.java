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
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.json.JsonMapper;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;
import com.example.notifications.messaging.OrderCreatedListener;
import com.example.notifications.messaging.OrderCreatedV2Listener;

/** Consumer-side contract test for order.created v2; the v1 consumer is checked to accept v1 as before. */
class OrderCreatedV2ListenerTest {

    private static final Path EVENTS = Path.of("..", "contracts", "events");

    private NotificationRepository repository;
    private OrderCreatedV2Listener listener;

    @BeforeEach
    void setUp() {
        repository = mock(NotificationRepository.class);
        when(repository.upsertConfirmationWithDeliveryOption(any()))
                .thenReturn(NotificationRepository.ConfirmationUpsert.CREATED);
        listener = new OrderCreatedV2Listener(repository, JsonMapper.builder().build());
    }

    private static String example() throws Exception {
        return Files.readString(EVENTS.resolve("order-created.v2.example.json"));
    }

    @ParameterizedTest
    @CsvSource({"EXPRESS, Express", "STANDARD, Standard"})
    void storesOrEnrichesTheConfirmationWithTheReadableDeliveryOption(String option, String label) throws Exception {
        listener.onOrderCreatedV2(message(example().replace("\"EXPRESS\"", "\"" + option + "\"")));

        ArgumentCaptor<Notification> captor = ArgumentCaptor.forClass(Notification.class);
        verify(repository).upsertConfirmationWithDeliveryOption(captor.capture());
        Notification n = captor.getValue();
        assertThat(n.orderId()).isEqualTo(UUID.fromString("0b9e7d52-8c4f-4e1a-b7d3-5f2a6c9e1d84"));
        assertThat(n.eventId()).isEqualTo(UUID.fromString("6f1c2a8e-3b0d-4f61-9a55-0c2d7e9b4a11"));
        assertThat(n.type()).isEqualTo("ORDER_CONFIRMED");
        assertThat(n.channel()).isEqualTo("IN_APP");
        assertThat(n.deliveryOption()).isEqualTo(option);
        assertThat(n.eventOccurredAt()).isEqualTo(Instant.parse("2026-12-15T10:15:30Z"));
        assertThat(n.message()).isEqualTo("Order 0b9e7d52-8c4f-4e1a-b7d3-5f2a6c9e1d84 confirmed: 1 item(s), 1 unit(s) reserved."
                + " Delivery: " + label + ".");
        verify(repository, never()).insertIfAbsent(any());
    }

    @Test
    void rejectsInvalidV2EventsWithoutRequeue() throws Exception {
        String example = example();
        for (String wrong : new String[] {
                example.replace("\"eventVersion\": 2", "\"eventVersion\": 1"),
                example.replace("\"eventVersion\": 2", "\"eventVersion\": 3"),
                example.replace("\"order.created\"", "\"order.cancelled\""),
                example.replaceAll(",\\s*\"deliveryOption\":\\s*\"EXPRESS\"", ""),
                example.replace("\"EXPRESS\"", "\"express\""),
                example.replace("\"EXPRESS\"", "\"OVERNIGHT\""),
                example.replace("\"orderId\"", "\"orderID\""),
                "{not json"}) {
            assertThatThrownBy(() -> listener.onOrderCreatedV2(message(wrong))).as(wrong)
                    .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        }
        verify(repository, never()).upsertConfirmationWithDeliveryOption(any());
    }

    @Test
    void theUnchangedV1ConsumerRejectsV2AndStillAcceptsV1() throws Exception {
        // Topology keeps v2 away from the v1 queue; should a v2 payload reach the v1 consumer anyway, it is dead-lettered.
        NotificationRepository v1Repository = mock(NotificationRepository.class);
        OrderCreatedListener v1 = new OrderCreatedListener(v1Repository, JsonMapper.builder().build());

        assertThatThrownBy(() -> v1.onOrderCreated(message(example())))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        v1.onOrderCreated(message(Files.readString(EVENTS.resolve("order-created.v1.example.json"))));
        verify(v1Repository).insertIfAbsent(any());
    }

    private static Message message(String body) {
        MessageProperties props = new MessageProperties();
        props.setContentType("application/json");
        return new Message(body.getBytes(StandardCharsets.UTF_8), props);
    }
}
