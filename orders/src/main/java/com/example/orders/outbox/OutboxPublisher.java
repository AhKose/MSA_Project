package com.example.orders.outbox;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.orders.OrdersProperties;

/**
 * Relays committed outbox rows to RabbitMQ (transactional outbox pattern).
 * Delivery is at-least-once: a row is marked published only after the broker confirmed it,
 * so a crash between confirm and commit causes a duplicate, which consumers de-duplicate by eventId.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int BATCH_SIZE = 50;
    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private final OutboxRepository outbox;
    private final RabbitTemplate rabbit;
    private final TransactionTemplate tx;
    private final String exchange;

    public OutboxPublisher(OutboxRepository outbox, RabbitTemplate rabbit, TransactionTemplate tx,
                           OrdersProperties props) {
        this.outbox = outbox;
        this.rabbit = rabbit;
        this.tx = tx;
        this.exchange = props.eventsExchange();
    }

    @Scheduled(fixedDelayString = "${orders.outbox.poll-interval-ms:250}")
    public void publishPending() {
        tx.executeWithoutResult(status -> {
            List<OutboxRepository.OutboxMessage> batch = outbox.lockUnpublished(BATCH_SIZE);
            for (OutboxRepository.OutboxMessage m : batch) {
                try {
                    send(m);
                } catch (RuntimeException e) {
                    // Keep the row unpublished; the next tick retries. Rows already confirmed in this batch commit.
                    log.warn("Publishing event {} failed, will retry: {}", m.eventId(), e.getMessage());
                    return;
                }
                outbox.markPublished(m.eventId(), Instant.now());
                log.info("Published {} v{} eventId={} orderId={}", m.eventType(), m.eventVersion(), m.eventId(),
                        m.aggregateId());
            }
        });
    }

    private void send(OutboxRepository.OutboxMessage m) {
        Message message = MessageBuilder.withBody(m.payload().getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(m.eventId().toString())
                .setType(m.routingKey())
                .setAppId("orders")
                .setTimestamp(Date.from(m.createdAt()))
                .setHeader("event-type", m.eventType())
                .setHeader("event-version", m.eventVersion())
                .build();
        rabbit.invoke(ops -> {
            ops.send(exchange, m.routingKey(), message);
            ops.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MS);
            return Boolean.TRUE;
        });
    }
}
