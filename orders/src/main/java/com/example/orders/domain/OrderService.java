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
import com.example.orders.outbox.OrderCreatedEventV1;
import com.example.orders.outbox.OrderCreatedEventV2;
import com.example.orders.outbox.OutboxRepository;

/**
 * Order creation workflow:
 * <ol>
 *   <li>persist the order as PENDING (so every attempt is traceable),</li>
 *   <li>ask Inventory to reserve all lines atomically (synchronous HTTP, idempotent per order ID),</li>
 *   <li>on success, set CONFIRMED and write order.created.v1 and order.created.v2 to the outbox in the same
 *       transaction (two logical events with distinct event IDs for the same order, so v1 and v2 consumers can be
 *       upgraded independently); on refusal, set REJECTED and emit no event.</li>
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

    /** Existing order creation API ({@code POST /api/orders}): items only, STANDARD delivery. */
    public Order create(List<Order.OrderLine> lines) {
        return create(lines, null, DeliveryOption.STANDARD);
    }

    /** Checkout with STANDARD delivery. */
    public Order create(List<Order.OrderLine> lines, DeliveryDetails delivery) {
        return create(lines, delivery, DeliveryOption.STANDARD);
    }

    /**
     * Shared by {@code POST /api/orders} and checkout ({@code POST /api/checkout}). The delivery option and, when
     * given, the delivery details are stored with the pending order in the same transaction. Delivery details stay
     * in the Orders database and are never copied into an event; the delivery option is published in
     * order.created.v2 only.
     */
    public Order create(List<Order.OrderLine> lines, DeliveryDetails delivery, DeliveryOption option) {
        rejectDuplicateSkus(lines);
        UUID orderId = UUID.randomUUID();
        orders.insertPending(orderId, lines, delivery, option, now());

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
            // Unchanged v1 for existing consumers ...
            UUID v1EventId = UUID.randomUUID();
            outbox.insert(new OutboxRepository.OutboxMessage(v1EventId, orderId, OrderCreatedEventV1.EVENT_TYPE,
                    OrderCreatedEventV1.EVENT_VERSION, OrderCreatedEventV1.ROUTING_KEY,
                    json.writeValueAsString(OrderCreatedEventV1.from(v1EventId, order)), order.updatedAt()));
            // ... and v2 with the delivery option, as a separate logical event of the same confirmation.
            UUID v2EventId = UUID.randomUUID();
            outbox.insert(new OutboxRepository.OutboxMessage(v2EventId, orderId, OrderCreatedEventV2.EVENT_TYPE,
                    OrderCreatedEventV2.EVENT_VERSION, OrderCreatedEventV2.ROUTING_KEY,
                    json.writeValueAsString(OrderCreatedEventV2.from(v2EventId, order)), order.updatedAt()));
            log.info("Order {} confirmed ({} delivery)", orderId, order.deliveryOption());
            return order;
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
}
