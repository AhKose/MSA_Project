package com.example.orders.domain;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.CancellationProperties;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.InventoryUnavailableException;
import com.example.orders.outbox.OrderCancelledEventV1;
import com.example.orders.outbox.OutboxRepository;

/**
 * Full cancellation of a confirmed order ({@code POST /api/orders/{orderId}/cancel}), recoverable from a temporarily
 * unavailable Inventory and from a lost Inventory response:
 * <ol>
 *   <li><b>Accept durably.</b> In one transaction: CONFIRMED -> CANCELLATION_PENDING (compare-and-set) and a row in
 *       {@code order_cancellations}. From here on the cancellation survives a restart of Orders.</li>
 *   <li><b>Release.</b> Ask Inventory to release the whole reservation. Inventory's release is idempotent per order:
 *       if an earlier call was applied but its answer was lost, a repeated call returns the same released lines
 *       without changing stock again. So the stock is released exactly once however often Orders asks.</li>
 *   <li><b>Complete</b> only with Inventory's confirmation, in one transaction: CANCELLATION_PENDING -> CANCELLED
 *       (compare-and-set), order.cancelled.v1 with the released lines into the outbox, cancellation row completed.
 *       Only the caller that wins the compare-and-set writes the event, so there is one logical event per order.</li>
 * </ol>
 * The request path makes one release attempt. If it fails, the caller gets the pending order and
 * {@link CancellationRecoveryJob} keeps retrying {@link #attemptRelease(UUID)} with backoff until it succeeds.
 */
@Service
public class OrderCancellationService {

    private static final Logger log = LoggerFactory.getLogger(OrderCancellationService.class);

    private final OrderRepository orders;
    private final CancellationRepository cancellations;
    private final OutboxRepository outbox;
    private final InventoryClient inventory;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final CancellationProperties props;
    private final Clock clock;

    @Autowired
    public OrderCancellationService(OrderRepository orders, CancellationRepository cancellations,
                                    OutboxRepository outbox, InventoryClient inventory, TransactionTemplate tx,
                                    JsonMapper json, CancellationProperties props) {
        this(orders, cancellations, outbox, inventory, tx, json, props, Clock.systemUTC());
    }

    public OrderCancellationService(OrderRepository orders, CancellationRepository cancellations,
                                    OutboxRepository outbox, InventoryClient inventory, TransactionTemplate tx,
                                    JsonMapper json, CancellationProperties props, Clock clock) {
        this.orders = orders;
        this.cancellations = cancellations;
        this.outbox = outbox;
        this.inventory = inventory;
        this.tx = tx;
        this.json = json;
        this.props = props;
        this.clock = clock;
    }

    /**
     * @return the order after this request: CANCELLED if Inventory's release is confirmed (now or earlier),
     *         CANCELLATION_PENDING if the cancellation is accepted but the release is not yet confirmed
     * @throws OrderNotFoundException       unknown order
     * @throws OrderNotCancellableException the order was never confirmed
     */
    public Order cancel(UUID orderId) {
        Order order = orders.findById(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
        switch (order.status()) {
            case CANCELLED, CANCELLATION_PENDING -> {
                // Already done, or already accepted and being recovered: no second release attempt from here.
                return order;
            }
            case CONFIRMED -> {
                // continue below
            }
            default -> throw new OrderNotCancellableException(orderId, order.status());
        }

        Boolean accepted = tx.execute(status -> {
            Instant now = now();
            if (!orders.transition(orderId, OrderStatus.CONFIRMED, OrderStatus.CANCELLATION_PENDING, now)) {
                return false;
            }
            // The recovery job leaves the row alone while this request makes its own attempt.
            cancellations.insert(orderId, now, now.plus(props.attemptLease()));
            return true;
        });
        if (!Boolean.TRUE.equals(accepted)) {
            log.info("Cancellation of order {} was accepted by a concurrent request", orderId);
            return orders.findById(orderId).orElseThrow();
        }
        log.info("Cancellation of order {} accepted", orderId);
        return attemptRelease(orderId);
    }

    /**
     * One release attempt for an accepted (pending) cancellation. Safe to call repeatedly and concurrently.
     *
     * @return the order afterwards: CANCELLED on success, otherwise still CANCELLATION_PENDING
     */
    public Order attemptRelease(UUID orderId) {
        List<Order.OrderLine> released;
        try {
            released = inventory.release(orderId);
        } catch (InventoryUnavailableException e) {
            cancellations.recordFailure(orderId, e.getMessage(), now(), props.retryInitialDelay(),
                    props.retryMaxDelay());
            log.warn("Release for cancelled order {} not confirmed, will retry: {}", orderId, e.getMessage());
            return orders.findById(orderId).orElseThrow();
        }
        return complete(orderId, released);
    }

    private Order complete(UUID orderId, List<Order.OrderLine> released) {
        return tx.execute(status -> {
            Instant cancelledAt = now();
            if (orders.transition(orderId, OrderStatus.CANCELLATION_PENDING, OrderStatus.CANCELLED, cancelledAt)) {
                UUID eventId = UUID.randomUUID();
                OrderCancelledEventV1 event = OrderCancelledEventV1.from(eventId, orderId, cancelledAt, released);
                outbox.insert(new OutboxRepository.OutboxMessage(eventId, orderId, OrderCancelledEventV1.EVENT_TYPE,
                        OrderCancelledEventV1.EVENT_VERSION, OrderCancelledEventV1.ROUTING_KEY,
                        json.writeValueAsString(event), cancelledAt));
                cancellations.markCompleted(orderId, cancelledAt);
                log.info("Order {} cancelled, Inventory released {}", orderId, released);
            } else {
                log.info("Order {} was already completed by a concurrent attempt", orderId);
            }
            return orders.findById(orderId).orElseThrow();
        });
    }

    private Instant now() {
        // Microsecond precision matches PostgreSQL timestamptz, so values read back compare equal.
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    public static class OrderNotFoundException extends RuntimeException {
        public OrderNotFoundException(UUID orderId) {
            super("Order " + orderId + " not found");
        }
    }

    /** The order was never confirmed (PENDING, REJECTED or FAILED), so there is nothing to cancel. */
    public static class OrderNotCancellableException extends RuntimeException {
        private final UUID orderId;
        private final OrderStatus status;

        public OrderNotCancellableException(UUID orderId, OrderStatus status) {
            super("Order " + orderId + " is " + status + "; only CONFIRMED orders can be cancelled");
            this.orderId = orderId;
            this.status = status;
        }

        public UUID orderId() {
            return orderId;
        }

        public OrderStatus status() {
            return status;
        }
    }
}
