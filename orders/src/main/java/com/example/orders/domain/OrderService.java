package com.example.orders.domain;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.InventoryUnavailableException;
import com.example.orders.inventory.ReservationOutcome;
import com.example.orders.outbox.OrderCancelledEventV1;
import com.example.orders.outbox.OrderCreatedEventV1;
import com.example.orders.outbox.OutboxRepository;

/**
 * Order creation workflow:
 * <ol>
 *   <li>persist the order as PENDING (so every attempt is traceable),</li>
 *   <li>ask Inventory to reserve all lines atomically (synchronous HTTP, idempotent per order ID),</li>
 *   <li>on success, set CONFIRMED and write order.created.v1 to the outbox in the same transaction;
 *       on refusal, set REJECTED and emit no event.</li>
 * </ol>
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orders;
    private final OutboxRepository outbox;
    private final InventoryClient inventory;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final Clock clock;

    public OrderService(OrderRepository orders, OutboxRepository outbox, InventoryClient inventory,
                        TransactionTemplate tx, JsonMapper json) {
        this.orders = orders;
        this.outbox = outbox;
        this.inventory = inventory;
        this.tx = tx;
        this.json = json;
        this.clock = Clock.systemUTC();
    }

    /** Existing order creation API ({@code POST /api/orders}): items only. */
    public Order create(List<Order.OrderLine> lines) {
        return create(lines, null);
    }

    /**
     * Shared by {@code POST /api/orders} and checkout ({@code POST /api/checkout}). Delivery details, when given,
     * are stored with the pending order in the same transaction. They stay in the Orders database and are
     * never copied into order.created.v1.
     */
    public Order create(List<Order.OrderLine> lines, DeliveryDetails delivery) {
        rejectDuplicateSkus(lines);
        UUID orderId = UUID.randomUUID();
        orders.insertPending(orderId, lines, delivery, now());

        ReservationOutcome outcome;
        try {
            outcome = inventory.reserve(orderId, lines);
        } catch (InventoryUnavailableException e) {
            orders.updateStatus(orderId, OrderStatus.FAILED, "INVENTORY_UNAVAILABLE", now());
            log.warn("Order {} failed: {}", orderId, e.getMessage());
            throw new OrderFailedException(orderId, e);
        }

        return switch (outcome) {
            case ReservationOutcome.Reserved r -> confirm(orderId);
            case ReservationOutcome.InsufficientStock s -> {
                orders.updateStatus(orderId, OrderStatus.REJECTED, "INSUFFICIENT_STOCK", now());
                log.info("Order {} rejected: insufficient stock {}", orderId, s.shortages());
                throw new InsufficientStockException(orderId, s.shortages());
            }
            case ReservationOutcome.UnknownProducts u -> {
                orders.updateStatus(orderId, OrderStatus.REJECTED, "UNKNOWN_PRODUCT", now());
                throw new UnknownProductException(orderId, u.unknownSkus());
            }
        };
    }

    private Order confirm(UUID orderId) {
        return tx.execute(status -> {
            orders.updateStatus(orderId, OrderStatus.CONFIRMED, null, now());
            Order order = orders.findById(orderId).orElseThrow();
            UUID eventId = UUID.randomUUID();
            OrderCreatedEventV1 event = OrderCreatedEventV1.from(eventId, order);
            outbox.insert(new OutboxRepository.OutboxMessage(eventId, orderId, OrderCreatedEventV1.EVENT_TYPE,
                    OrderCreatedEventV1.EVENT_VERSION, OrderCreatedEventV1.ROUTING_KEY,
                    json.writeValueAsString(event), order.updatedAt()));
            log.info("Order {} confirmed", orderId);
            return order;
        });
    }

    /**
     * Full cancellation ({@code POST /api/orders/{orderId}/cancel}):
     * <ol>
     *   <li>an already CANCELLED order is returned unchanged (idempotent: no second release, no second event);</li>
     *   <li>only a CONFIRMED order can be cancelled; PENDING, REJECTED and FAILED orders were never confirmed;</li>
     *   <li>Inventory releases the whole reservation (synchronous HTTP, idempotent per order ID);</li>
     *   <li>then, in one transaction, CONFIRMED -> CANCELLED (conditional update) and order.cancelled.v1, carrying
     *       the quantities Inventory released, goes to the outbox. Only the request that wins the status change
     *       writes the event, so concurrent cancellations still produce one logical event.</li>
     * </ol>
     * If Inventory cannot be reached, nothing changes in Orders and the order stays CONFIRMED; retrying is safe.
     */
    public Order cancel(UUID orderId) {
        Order order = orders.findById(orderId).orElseThrow(() -> new OrderNotFoundException(orderId));
        if (order.status() == OrderStatus.CANCELLED) {
            return order;
        }
        if (order.status() != OrderStatus.CONFIRMED) {
            throw new OrderNotCancellableException(orderId, order.status());
        }

        List<Order.OrderLine> released;
        try {
            released = inventory.release(orderId);
        } catch (InventoryUnavailableException e) {
            log.warn("Cancellation of order {} not possible now: {}", orderId, e.getMessage());
            throw new CancellationUnavailableException(orderId, e);
        }

        return tx.execute(status -> {
            if (!orders.markCancelled(orderId, now())) {
                // Another request cancelled it in the meantime and wrote the (only) event.
                Order current = orders.findById(orderId).orElseThrow();
                if (current.status() != OrderStatus.CANCELLED) {
                    throw new OrderNotCancellableException(orderId, current.status());
                }
                return current;
            }
            Order cancelled = orders.findById(orderId).orElseThrow();
            UUID eventId = UUID.randomUUID();
            OrderCancelledEventV1 event = OrderCancelledEventV1.from(eventId, orderId, cancelled.updatedAt(), released);
            outbox.insert(new OutboxRepository.OutboxMessage(eventId, orderId, OrderCancelledEventV1.EVENT_TYPE,
                    OrderCancelledEventV1.EVENT_VERSION, OrderCancelledEventV1.ROUTING_KEY,
                    json.writeValueAsString(event), cancelled.updatedAt()));
            log.info("Order {} cancelled, released {}", orderId, released);
            return cancelled;
        });
    }

    private static void rejectDuplicateSkus(List<Order.OrderLine> lines) {
        Set<String> seen = new HashSet<>();
        for (Order.OrderLine line : lines) {
            if (!seen.add(line.sku())) {
                throw new InvalidOrderException("SKU '" + line.sku() + "' appears more than once; combine the quantities");
            }
        }
    }

    private Instant now() {
        // Microsecond precision matches PostgreSQL timestamptz, so values read back compare equal.
        return clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    public static class InsufficientStockException extends RuntimeException {
        private final UUID orderId;
        private final List<ReservationOutcome.Shortage> shortages;

        public InsufficientStockException(UUID orderId, List<ReservationOutcome.Shortage> shortages) {
            super("Insufficient stock for order " + orderId);
            this.orderId = orderId;
            this.shortages = shortages;
        }

        public UUID orderId() {
            return orderId;
        }

        public List<ReservationOutcome.Shortage> shortages() {
            return shortages;
        }
    }

    public static class UnknownProductException extends RuntimeException {
        private final UUID orderId;
        private final List<String> unknownSkus;

        public UnknownProductException(UUID orderId, List<String> unknownSkus) {
            super("Unknown products " + unknownSkus);
            this.orderId = orderId;
            this.unknownSkus = unknownSkus;
        }

        public UUID orderId() {
            return orderId;
        }

        public List<String> unknownSkus() {
            return unknownSkus;
        }
    }

    public static class OrderFailedException extends RuntimeException {
        private final UUID orderId;

        public OrderFailedException(UUID orderId, Throwable cause) {
            super("Inventory unavailable for order " + orderId, cause);
            this.orderId = orderId;
        }

        public UUID orderId() {
            return orderId;
        }
    }

    public static class InvalidOrderException extends RuntimeException {
        public InvalidOrderException(String message) {
            super(message);
        }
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

    /** Inventory could not release the reservation; the order is unchanged (still CONFIRMED). */
    public static class CancellationUnavailableException extends RuntimeException {
        private final UUID orderId;

        public CancellationUnavailableException(UUID orderId, Throwable cause) {
            super("Inventory unavailable while cancelling order " + orderId, cause);
            this.orderId = orderId;
        }

        public UUID orderId() {
            return orderId;
        }
    }
}
