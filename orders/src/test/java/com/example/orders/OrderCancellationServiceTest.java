package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.domain.CancellationRepository;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderCancellationService;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderStatus;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.InventoryUnavailableException;
import com.example.orders.outbox.OutboxRepository;

/** Cancellation workflow with mocked persistence: accept durably, release, complete once; pending on failure. */
class OrderCancellationServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final List<Order.OrderLine> LINES =
            List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1));

    private OrderRepository orders;
    private CancellationRepository cancellations;
    private OutboxRepository outbox;
    private InventoryClient inventory;
    private OrderCancellationService service;
    private final UUID id = UUID.randomUUID();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        orders = mock(OrderRepository.class);
        cancellations = mock(CancellationRepository.class);
        outbox = mock(OutboxRepository.class);
        inventory = mock(InventoryClient.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        service = new OrderCancellationService(orders, cancellations, outbox, inventory, tx, JsonMapper.builder().build(),
                Duration.ofSeconds(7), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private Order order(OrderStatus status) {
        return new Order(id, status, null, NOW.minusSeconds(3600), NOW, LINES);
    }

    @Test
    void confirmedReleaseInTheRequestCompletesImmediatelyWithOneEvent() {
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CONFIRMED)),
                Optional.of(order(OrderStatus.CANCELLED)));
        when(orders.markCancellationPending(eq(id), any())).thenReturn(true);
        when(inventory.release(id)).thenReturn(LINES);
        when(orders.markCancelled(eq(id), any())).thenReturn(true);

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLED);

        var order = inOrder(orders, cancellations, inventory, outbox);
        order.verify(orders).markCancellationPending(id, NOW);
        order.verify(cancellations).insert(id, NOW, NOW.plusSeconds(7));
        order.verify(inventory).release(id);
        order.verify(orders).markCancelled(id, NOW);
        ArgumentCaptor<OutboxRepository.OutboxMessage> event = ArgumentCaptor.forClass(OutboxRepository.OutboxMessage.class);
        order.verify(outbox).insert(event.capture());
        order.verify(cancellations).markCompleted(id, NOW);
        assertThat(event.getValue().routingKey()).isEqualTo("order.cancelled.v1");
        assertThat(event.getValue().payload()).contains("\"status\":\"CANCELLED\"",
                "{\"sku\":\"KB-001\",\"quantity\":2}", "{\"sku\":\"MS-002\",\"quantity\":1}");
    }

    @Test
    void unavailableInventoryLeavesTheCancellationPendingWithoutAnEvent() {
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CONFIRMED)),
                Optional.of(order(OrderStatus.CANCELLATION_PENDING)));
        when(orders.markCancellationPending(eq(id), any())).thenReturn(true);
        when(inventory.release(id)).thenThrow(new InventoryUnavailableException("Inventory could not be reached", null));

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);

        verify(cancellations).insert(eq(id), any(), any());
        verify(cancellations).recordFailure(id, "Inventory could not be reached");
        verify(orders, never()).markCancelled(any(), any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void anyOtherClientFailureAlsoLeavesItPending() {
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CONFIRMED)),
                Optional.of(order(OrderStatus.CANCELLATION_PENDING)));
        when(orders.markCancellationPending(eq(id), any())).thenReturn(true);
        when(inventory.release(id)).thenThrow(new IllegalStateException("connection reset"));

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        verify(outbox, never()).insert(any());
    }

    @Test
    void repeatedRequestWhilePendingReturnsThePendingOrderWithoutCallingInventory() {
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CANCELLATION_PENDING)));

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);

        verify(inventory, never()).release(any());
        verify(orders, never()).markCancellationPending(any(), any());
        verify(cancellations, never()).insert(any(), any(), any());
    }

    @Test
    void repeatedRequestAfterCompletionChangesNothing() {
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CANCELLED)));

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLED);

        verify(inventory, never()).release(any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void concurrentRequestThatLosesTheAcceptanceReturnsTheCurrentStateWithoutReleasing() {
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CONFIRMED)),
                Optional.of(order(OrderStatus.CANCELLATION_PENDING)));
        when(orders.markCancellationPending(eq(id), any())).thenReturn(false);

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);

        verify(cancellations, never()).insert(any(), any(), any());
        verify(inventory, never()).release(any());
    }

    @Test
    void recoveryAttemptCompletesAPendingCancellation() {
        when(inventory.release(id)).thenReturn(LINES);
        when(orders.markCancelled(eq(id), any())).thenReturn(true);
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CANCELLED)));

        assertThat(service.attemptRelease(id).status()).isEqualTo(OrderStatus.CANCELLED);

        verify(outbox).insert(any());
        verify(cancellations).markCompleted(id, NOW);
    }

    @Test
    void attemptThatLosesTheCompletionRaceWritesNoSecondEvent() {
        when(inventory.release(id)).thenReturn(LINES);
        when(orders.markCancelled(eq(id), any())).thenReturn(false);
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CANCELLED)));

        assertThat(service.attemptRelease(id).status()).isEqualTo(OrderStatus.CANCELLED);

        verify(outbox, never()).insert(any());
        verify(cancellations).markCompleted(id, NOW); // idempotent in SQL
    }

    @Test
    void failedRecoveryAttemptRecordsTheErrorAndStaysPending() {
        when(inventory.release(id)).thenThrow(new InventoryUnavailableException("Inventory answered 503 to release", null));
        when(orders.findById(id)).thenReturn(Optional.of(order(OrderStatus.CANCELLATION_PENDING)));

        assertThat(service.attemptRelease(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);

        verify(cancellations).recordFailure(eq(id), anyString());
        verify(orders, never()).markCancelled(any(), any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void neverConfirmedAndUnknownOrdersAreRefused() {
        for (OrderStatus status : List.of(OrderStatus.PENDING, OrderStatus.REJECTED, OrderStatus.FAILED)) {
            when(orders.findById(id)).thenReturn(Optional.of(order(status)));
            assertThatThrownBy(() -> service.cancel(id))
                    .isInstanceOfSatisfying(OrderCancellationService.OrderNotCancellableException.class,
                            e -> assertThat(e.status()).isEqualTo(status));
        }
        UUID unknown = UUID.randomUUID();
        when(orders.findById(unknown)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.cancel(unknown))
                .isInstanceOf(OrderCancellationService.OrderNotFoundException.class);

        verify(inventory, never()).release(any());
        verify(orders, never()).markCancellationPending(any(), any());
    }
}
