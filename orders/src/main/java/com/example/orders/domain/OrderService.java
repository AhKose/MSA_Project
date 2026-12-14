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
 * Order creation workflow (full cancellation: see {@link #cancel(UUID)}):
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
     *   <li>an already CANCELLED order is returned unchanged (no Inventory call, no second event);</li>
     *   <li>only a CONFIRMED order can be cancelled; any other status was never confirmed;</li>
     *   <li>Inventory releases the whole reservation (synchronous HTTP, idempotent per order ID);</li>
     *   <li>then, in one transaction, CONFIRMED becomes CANCELLED (compare-and-set) and order.cancelled.v1 with
     *       the released quantities is written to the outbox. A concurrent request that loses the compare-and-set
     *       writes nothing, so there is exactly one logical cancellation event per order.</li>
     * </ol>
     * If Inventory fails, the order stays CONFIRMED and the request can simply be repeated.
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
            log.warn("Cancellation of order {} failed, order stays CONFIRMED: {}", orderId, e.getMessage());
            throw new CancellationFailedException(orderId, e);
        }

        return tx.execute(status -> {
            Instant cancelledAt = now();
            if (orders.transition(orderId, OrderStatus.CONFIRMED, OrderStatus.CANCELLED, cancelledAt)) {
                UUID eventId = UUID.randomUUID();
                OrderCancelledEventV1 event = OrderCancelledEventV1.from(eventId, orderId, cancelledAt, released);
                outbox.insert(new OutboxRepository.OutboxMessage(eventId, orderId, OrderCancelledEventV1.EVENT_TYPE,
                        OrderCancelledEventV1.EVENT_VERSION, OrderCancelledEventV1.ROUTING_KEY,
                        json.writeValueAsString(event), cancelledAt));
                log.info("Order {} cancelled, released {}", orderId, released);
            } else {
                log.info("Order {} was cancelled by a concurrent request", orderId);
            }
            return orders.findById(orderId).orElseThrow();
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

    /** Inventory did not release the reservation; the order is unchanged (still CONFIRMED). */
    public static class CancellationFailedException extends RuntimeException {
        private final UUID orderId;

        public CancellationFailedException(UUID orderId, Throwable cause) {
            super("Inventory could not release the reservation of order " + orderId, cause);
            this.orderId = orderId;
        }

        public UUID orderId() {
            return orderId;
        }
    }
}
