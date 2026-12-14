package com.example.orders.domain;

import java.time.Clock;
import java.time.Duration;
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

import com.example.orders.OrdersProperties;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.outbox.OrderCancelledEventV1;
import com.example.orders.outbox.OutboxRepository;

/**
 * Full cancellation of confirmed orders ({@code POST /api/orders/{orderId}/cancel}), recoverable from temporary
 * Inventory failures:
 * <ol>
 *   <li><b>Accept durably.</b> In one transaction, CONFIRMED -> CANCELLATION_PENDING (conditional update) and a row in
 *       {@code order_cancellations}. From here on the cancellation survives an Orders restart.</li>
 *   <li><b>Release.</b> Ask Inventory to release the whole reservation ({@code POST /api/reservations/{id}/release},
 *       idempotent per order ID, so it releases the stock once however often it is called).</li>
 *   <li><b>Complete</b> only once Inventory confirmed the release: in one transaction, CANCELLATION_PENDING -> CANCELLED
 *       (conditional update), order.cancelled.v1 with the released quantities into the outbox, and the cancellation row
 *       marked completed. Only the caller that wins the status change writes the event.</li>
 * </ol>
 * If step 2 fails (Inventory unavailable, timeout, or the successful answer is lost), the order stays
 * CANCELLATION_PENDING and {@link CancellationRecovery} repeats steps 2 and 3 with backoff until Inventory confirms.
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
    private final Duration firstRetryDelay;
    private final Clock clock;

    @Autowired
    public OrderCancellationService(OrderRepository orders, CancellationRepository cancellations, OutboxRepository outbox,
                                    InventoryClient inventory, TransactionTemplate tx, JsonMapper json,
                                    OrdersProperties props) {
        // The request makes the first attempt itself; recovery waits until that call (connect + read timeout)
        // has certainly ended. Overlapping attempts would be harmless, merely wasteful.
        this(orders, cancellations, outbox, inventory, tx, json,
                props.cancellationRetry().initialDelay().plus(props.inventoryTimeout().multipliedBy(2)),
                Clock.systemUTC());
    }

    public OrderCancellationService(OrderRepository orders, CancellationRepository cancellations, OutboxRepository outbox,
                                    InventoryClient inventory, TransactionTemplate tx, JsonMapper json,
                                    Duration firstRetryDelay, Clock clock) {
        this.orders = orders;
        this.cancellations = cancellations;
        this.outbox = outbox;
        this.inventory = inventory;
        this.tx = tx;
        this.json = json;
        this.firstRetryDelay = firstRetryDelay;
        this.clock = clock;
    }

    /**
     * @return the order: CANCELLED if Inventory confirmed the release (now or earlier), CANCELLATION_PENDING if the
     *         cancellation is accepted but the release is not yet confirmed
     * @throws OrderNotFoundException       unknown order
     * @throws OrderNotCancellableException the order was never confirmed (PENDING, REJECTED, FAILED)
     */
    public Order cancel(UUID orderId) {
        Order order = orders.findById(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
        switch (order.status()) {
            case CANCELLED, CANCELLATION_PENDING -> {
                return order; // repeated request: nothing new happens; a pending one is completed by recovery
            }
            case CONFIRMED -> {
            }
            default -> throw new OrderNotCancellableException(orderId, order.status());
        }

        Boolean accepted = tx.execute(status -> {
            Instant now = now();
            if (!orders.markCancellationPending(orderId, now)) {
                return false;
            }
            cancellations.insert(orderId, now, now.plus(firstRetryDelay));
            return true;
        });
        if (!Boolean.TRUE.equals(accepted)) {
            // A concurrent request accepted it first (or the status changed meanwhile).
            Order current = orders.findById(orderId).orElseThrow();
            if (current.status() == OrderStatus.CANCELLED || current.status() == OrderStatus.CANCELLATION_PENDING) {
                return current;
            }
            throw new OrderNotCancellableException(orderId, current.status());
        }
        log.info("Cancellation of order {} accepted", orderId);
        return attemptRelease(orderId);
    }

    /**
     * One release attempt for an accepted cancellation (request path and {@link CancellationRecovery}).
     * Safe to call concurrently and repeatedly: Inventory releases once, and only one caller completes.
     *
     * @return the order after the attempt (CANCELLED, or still CANCELLATION_PENDING)
     */
    public Order attemptRelease(UUID orderId) {
        List<Order.OrderLine> released;
        try {
            released = inventory.release(orderId);
        } catch (RuntimeException e) {
            // InventoryUnavailableException (unreachable, timeout, lost or unexpected answer) or any other client
            // failure: the release is not confirmed, so the cancellation stays pending and is retried.
            cancellations.recordFailure(orderId, e.getMessage());
            log.warn("Release for cancelled order {} not confirmed, will retry: {}", orderId, e.getMessage());
            return orders.findById(orderId).orElseThrow();
        }
        return complete(orderId, released);
    }

    private Order complete(UUID orderId, List<Order.OrderLine> released) {
        return tx.execute(status -> {
            Instant now = now();
            if (orders.markCancelled(orderId, now)) {
                Order cancelled = orders.findById(orderId).orElseThrow();
                UUID eventId = UUID.randomUUID();
                OrderCancelledEventV1 event = OrderCancelledEventV1.from(eventId, orderId, cancelled.updatedAt(), released);
                outbox.insert(new OutboxRepository.OutboxMessage(eventId, orderId, OrderCancelledEventV1.EVENT_TYPE,
                        OrderCancelledEventV1.EVENT_VERSION, OrderCancelledEventV1.ROUTING_KEY,
                        json.writeValueAsString(event), cancelled.updatedAt()));
                cancellations.markCompleted(orderId, now);
                log.info("Order {} cancelled, released {}", orderId, released);
                return cancelled;
            }
            // Someone else completed it first (and wrote the only event).
            Order current = orders.findById(orderId).orElseThrow();
            if (current.status() == OrderStatus.CANCELLED) {
                cancellations.markCompleted(orderId, now);
            }
            return current;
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
