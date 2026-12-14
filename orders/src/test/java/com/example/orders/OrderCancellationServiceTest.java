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

import java.time.Duration;
import java.time.Instant;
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

/** Workflow rules of full cancellation, with the repositories and the Inventory client mocked. */
class OrderCancellationServiceTest {

    private static final CancellationProperties PROPS =
            new CancellationProperties(Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(10), 20);
    private static final List<Order.OrderLine> RELEASED =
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
        service = new OrderCancellationService(orders, cancellations, outbox, inventory, tx,
                JsonMapper.builder().build(), PROPS);
    }

    private Optional<Order> order(OrderStatus status) {
        Instant t = Instant.parse("2026-12-01T09:00:00Z");
        return Optional.of(new Order(id, status, null, t, t, RELEASED));
    }

    @Test
    void confirmedReleaseAcceptsDurablyThenReleasesThenWritesOneEvent() {
        when(orders.findById(id)).thenReturn(order(OrderStatus.CONFIRMED), order(OrderStatus.CANCELLED));
        when(orders.transition(any(), any(), any(), any())).thenReturn(true);
        when(inventory.release(id)).thenReturn(RELEASED);

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLED);

        var order = inOrder(orders, cancellations, inventory, outbox);
        order.verify(orders).transition(eq(id), eq(OrderStatus.CONFIRMED), eq(OrderStatus.CANCELLATION_PENDING), any());
        order.verify(cancellations).insert(eq(id), any(), any());
        order.verify(inventory).release(id);
        order.verify(orders).transition(eq(id), eq(OrderStatus.CANCELLATION_PENDING), eq(OrderStatus.CANCELLED), any());
        order.verify(outbox).insert(any());
        order.verify(cancellations).markCompleted(eq(id), any());

        ArgumentCaptor<OutboxRepository.OutboxMessage> captor = ArgumentCaptor.forClass(OutboxRepository.OutboxMessage.class);
        verify(outbox).insert(captor.capture());
        OutboxRepository.OutboxMessage m = captor.getValue();
        assertThat(m.routingKey()).isEqualTo("order.cancelled.v1");
        assertThat(m.eventType()).isEqualTo("order.cancelled");
        assertThat(m.payload()).contains("\"orderId\":\"" + id + "\"", "\"status\":\"CANCELLED\"",
                "{\"sku\":\"KB-001\",\"quantity\":2}", "{\"sku\":\"MS-002\",\"quantity\":1}");
    }

    @Test
    void inventoryUnavailableLeavesTheCancellationPendingWithoutAnEvent() {
        when(orders.findById(id)).thenReturn(order(OrderStatus.CONFIRMED), order(OrderStatus.CANCELLATION_PENDING));
        when(orders.transition(any(), any(), any(), any())).thenReturn(true);
        when(inventory.release(id)).thenThrow(new InventoryUnavailableException("Inventory could not be reached", null));

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);

        verify(cancellations).insert(eq(id), any(), any());
        verify(cancellations).recordFailure(eq(id), anyString(), any(), eq(Duration.ofSeconds(1)), eq(Duration.ofSeconds(10)));
        verify(orders, never()).transition(any(), eq(OrderStatus.CANCELLATION_PENDING), eq(OrderStatus.CANCELLED), any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void retryWhilePendingReturnsThePendingOrderWithoutCallingInventory() {
        when(orders.findById(id)).thenReturn(order(OrderStatus.CANCELLATION_PENDING));

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);

        verify(inventory, never()).release(any());
        verify(orders, never()).transition(any(), any(), any(), any());
        verify(cancellations, never()).insert(any(), any(), any());
    }

    @Test
    void requestAfterCompletionReturnsTheCancelledOrderAndChangesNothing() {
        when(orders.findById(id)).thenReturn(order(OrderStatus.CANCELLED));

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLED);

        verify(inventory, never()).release(any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void recoveryAttemptCompletesWithTheReleasedLinesInventoryReturns() {
        // e.g. the first call was applied by Inventory but its answer was lost: the replay returns the same lines.
        when(inventory.release(id)).thenReturn(RELEASED);
        when(orders.transition(eq(id), eq(OrderStatus.CANCELLATION_PENDING), eq(OrderStatus.CANCELLED), any())).thenReturn(true);
        when(orders.findById(id)).thenReturn(order(OrderStatus.CANCELLED));

        assertThat(service.attemptRelease(id).status()).isEqualTo(OrderStatus.CANCELLED);
        verify(outbox).insert(any());
        verify(cancellations).markCompleted(eq(id), any());
    }

    @Test
    void anAttemptThatLosesTheRaceToCompleteWritesNoSecondEvent() {
        when(inventory.release(id)).thenReturn(RELEASED);
        when(orders.transition(any(), any(), any(), any())).thenReturn(false);
        when(orders.findById(id)).thenReturn(order(OrderStatus.CANCELLED));

        assertThat(service.attemptRelease(id).status()).isEqualTo(OrderStatus.CANCELLED);
        verify(outbox, never()).insert(any());
        verify(cancellations, never()).markCompleted(any(), any());
    }

    @Test
    void aConcurrentRequestThatLosesTheAcceptanceDoesNotCallInventory() {
        when(orders.findById(id)).thenReturn(order(OrderStatus.CONFIRMED), order(OrderStatus.CANCELLATION_PENDING));
        when(orders.transition(any(), any(), any(), any())).thenReturn(false);

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        verify(cancellations, never()).insert(any(), any(), any());
        verify(inventory, never()).release(any());
    }

    @Test
    void unknownOrderIsNotFound() {
        when(orders.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.cancel(id))
                .isInstanceOf(OrderCancellationService.OrderNotFoundException.class);
        verify(inventory, never()).release(any());
    }

    @Test
    void ordersThatWereNeverConfirmedCannotBeCancelled() {
        for (OrderStatus status : List.of(OrderStatus.PENDING, OrderStatus.REJECTED, OrderStatus.FAILED)) {
            when(orders.findById(id)).thenReturn(order(status));

            assertThatThrownBy(() -> service.cancel(id)).as("cancel %s order", status)
                    .isInstanceOfSatisfying(OrderCancellationService.OrderNotCancellableException.class,
                            e -> assertThat(e.status()).isEqualTo(status));
        }
        verify(inventory, never()).release(any());
        verify(cancellations, never()).insert(any(), any(), any());
        verify(outbox, never()).insert(any());
    }
}
