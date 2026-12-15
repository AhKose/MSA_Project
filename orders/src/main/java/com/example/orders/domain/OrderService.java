package com.example.orders.domain;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.InventoryUnavailableException;
import com.example.orders.inventory.ReservationOutcome;
import com.example.orders.outbox.OrderCancelledEventV1;
import com.example.orders.outbox.OrderCreatedEventV1;
import com.example.orders.outbox.OrderCreatedEventV2;
import com.example.orders.outbox.OutboxRepository;

/**
 * Order creation workflow:
 * <ol>
 *   <li>persist the order as PENDING (so every attempt is traceable),</li>
 *   <li>ask Inventory to reserve all lines atomically (synchronous HTTP, idempotent per order ID),</li>
 *   <li>on success, set CONFIRMED and write both confirmation versions to the outbox in the same transaction;
 *       on refusal, set REJECTED and emit no event.</li>
 * </ol>
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);
    private static final Duration CANCELLATION_RETRY_DELAY = Duration.ofSeconds(2);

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
        return create(lines, null, DeliveryOption.STANDARD);
    }

    /**
     * Shared by {@code POST /api/orders} and checkout ({@code POST /api/checkout}). Delivery details, when given,
     * are stored with the pending order in the same transaction. They stay in the Orders database and are
     * never copied into confirmation events.
     */
    public Order create(List<Order.OrderLine> lines, DeliveryDetails delivery, DeliveryOption deliveryOption) {
        rejectDuplicateSkus(lines);
        UUID orderId = UUID.randomUUID();
        orders.insertPending(orderId, lines, delivery, deliveryOption, now());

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
            UUID v2EventId = UUID.randomUUID();
            var v2 = OrderCreatedEventV2.from(v2EventId, order);
            outbox.insert(new OutboxRepository.OutboxMessage(v2EventId, orderId, OrderCreatedEventV2.EVENT_TYPE,
                    OrderCreatedEventV2.EVENT_VERSION, OrderCreatedEventV2.ROUTING_KEY,
                    json.writeValueAsString(v2), order.updatedAt()));
            log.info("Order {} confirmed", orderId);
            return order;
        });
    }

    public Optional<Order> cancel(UUID orderId) {
        // Read pending orders without waiting on an Inventory call already in progress.
        Optional<Order> order = orders.findById(orderId);
        if (order.isEmpty() || order.get().status() != OrderStatus.CONFIRMED) {
            return order.map(this::existingCancellation);
        }

        // Commit acceptance before contacting Inventory so a restart can resume even if the reply is lost.
        boolean accepted = tx.execute(status -> {
            Order current = orders.findByIdForUpdate(orderId).orElseThrow();
            if (current.status() != OrderStatus.CONFIRMED) {
                return false;
            }
            Instant now = now();
            orders.markCancellationPending(orderId, now, now.plus(CANCELLATION_RETRY_DELAY));
            return true;
        });
        if (!accepted) {
            return orders.findById(orderId).map(this::existingCancellation);
        }
        return tx.execute(status -> orders.findByIdForUpdate(orderId).map(this::tryRelease));
    }

    private Order existingCancellation(Order order) {
        if (order.status() != OrderStatus.CANCELLATION_PENDING && order.status() != OrderStatus.CANCELLED) {
            throw new OrderNotConfirmedException(order.id(), order.status());
        }
        return order;
    }

    @Scheduled(fixedDelayString = "${orders.cancellation.poll-interval-ms:500}")
    public void retryPendingCancellation() {
        tx.executeWithoutResult(status -> orders.lockNextCancellation(now()).ifPresent(orderId ->
                tryRelease(orders.findById(orderId).orElseThrow())));
    }

    private Order tryRelease(Order order) {
        if (order.status() != OrderStatus.CANCELLATION_PENDING) {
            return existingCancellation(order);
        }

        // Both callers hold the order lock. Inventory recognizes replays after committing the release.
        try {
            inventory.release(order.id());
        } catch (InventoryUnavailableException e) {
            orders.postponeCancellation(order.id(), now().plus(CANCELLATION_RETRY_DELAY));
            log.warn("Cancellation of order {} awaits Inventory confirmation: {}", order.id(), e.getMessage());
            return order;
        }

        Instant cancelledAt = now();
        orders.updateStatus(order.id(), OrderStatus.CANCELLED, null, cancelledAt);
        Order cancelled = new Order(order.id(), OrderStatus.CANCELLED, null, order.createdAt(), cancelledAt,
                order.items(), order.deliveryOption());
        UUID eventId = UUID.randomUUID();
        var event = OrderCancelledEventV1.from(eventId, cancelled);
        outbox.insert(new OutboxRepository.OutboxMessage(eventId, order.id(), OrderCancelledEventV1.EVENT_TYPE,
                OrderCancelledEventV1.EVENT_VERSION, OrderCancelledEventV1.ROUTING_KEY,
                json.writeValueAsString(event), cancelledAt));
        log.info("Order {} cancelled", order.id());
        return cancelled;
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

    public static class OrderNotConfirmedException extends RuntimeException {
        public OrderNotConfirmedException(UUID orderId, OrderStatus status) {
            super("Order " + orderId + " cannot be cancelled with status " + status);
        }
    }
}
