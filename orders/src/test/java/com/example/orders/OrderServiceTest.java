package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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

import com.example.orders.domain.Order;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.domain.OrderStatus;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.InventoryUnavailableException;
import com.example.orders.inventory.ReservationOutcome;
import com.example.orders.outbox.OutboxRepository;

class OrderServiceTest {

    private OrderRepository orders;
    private OutboxRepository outbox;
    private InventoryClient inventory;
    private OrderService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        orders = mock(OrderRepository.class);
        outbox = mock(OutboxRepository.class);
        inventory = mock(InventoryClient.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        service = new OrderService(orders, outbox, inventory, tx, JsonMapper.builder().build());
    }

    @Test
    void confirmedOrderWritesOrderCreatedV1ToOutbox() {
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.Reserved());
        when(orders.findById(any())).thenAnswer(inv -> Optional.of(new Order(inv.getArgument(0), OrderStatus.CONFIRMED,
                null, Instant.now(), Instant.now(), List.of(new Order.OrderLine("KB-001", 2)))));

        Order order = service.create(List.of(new Order.OrderLine("KB-001", 2)));

        assertThat(order.status()).isEqualTo(OrderStatus.CONFIRMED);
        ArgumentCaptor<OutboxRepository.OutboxMessage> captor = ArgumentCaptor.forClass(OutboxRepository.OutboxMessage.class);
        verify(outbox).insert(captor.capture());
        assertThat(captor.getValue().routingKey()).isEqualTo("order.created.v1");
        assertThat(captor.getValue().payload()).contains(order.id().toString());
    }

    @Test
    void insufficientStockRejectsOrderAndPublishesNothing() {
        var shortage = new ReservationOutcome.Shortage("CB-005", 5, 3);
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.InsufficientStock(List.of(shortage)));

        assertThatThrownBy(() -> service.create(List.of(new Order.OrderLine("CB-005", 5))))
                .isInstanceOfSatisfying(OrderService.InsufficientStockException.class,
                        e -> assertThat(e.shortages()).containsExactly(shortage));

        verify(orders).updateStatus(any(UUID.class), eq(OrderStatus.REJECTED), eq("INSUFFICIENT_STOCK"), any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void unreachableInventoryMarksOrderFailed() {
        when(inventory.reserve(any(), anyList())).thenThrow(new InventoryUnavailableException("down", null));

        assertThatThrownBy(() -> service.create(List.of(new Order.OrderLine("KB-001", 1))))
                .isInstanceOf(OrderService.OrderFailedException.class);

        verify(orders).updateStatus(any(UUID.class), eq(OrderStatus.FAILED), eq("INVENTORY_UNAVAILABLE"), any());
        verify(outbox, never()).insert(any());
    }

    // ---- full cancellation ----------------------------------------------------------------------------------

    private Order order(UUID id, OrderStatus status) {
        Instant t = Instant.parse("2026-12-01T09:00:00Z");
        return new Order(id, status, null, t, t,
                List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1)));
    }

    @Test
    void cancellingAConfirmedOrderReleasesStockThenWritesOneOrderCancelledV1() {
        UUID id = UUID.randomUUID();
        List<Order.OrderLine> released = List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1));
        when(orders.findById(id)).thenReturn(Optional.of(order(id, OrderStatus.CONFIRMED)),
                Optional.of(order(id, OrderStatus.CANCELLED)));
        when(inventory.release(id)).thenReturn(released);
        when(orders.transition(eq(id), eq(OrderStatus.CONFIRMED), eq(OrderStatus.CANCELLED), any())).thenReturn(true);

        Order cancelled = service.cancel(id);

        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);
        var inOrder = org.mockito.Mockito.inOrder(inventory, orders, outbox);
        inOrder.verify(inventory).release(id);
        inOrder.verify(orders).transition(eq(id), eq(OrderStatus.CONFIRMED), eq(OrderStatus.CANCELLED), any());
        inOrder.verify(outbox).insert(any());
        ArgumentCaptor<OutboxRepository.OutboxMessage> captor = ArgumentCaptor.forClass(OutboxRepository.OutboxMessage.class);
        verify(outbox).insert(captor.capture());
        OutboxRepository.OutboxMessage m = captor.getValue();
        assertThat(m.routingKey()).isEqualTo("order.cancelled.v1");
        assertThat(m.eventType()).isEqualTo("order.cancelled");
        assertThat(m.eventVersion()).isEqualTo(1);
        assertThat(m.aggregateId()).isEqualTo(id);
        assertThat(m.payload()).contains("\"eventId\":\"" + m.eventId() + "\"")
                .contains("\"orderId\":\"" + id + "\"")
                .contains("\"status\":\"CANCELLED\"")
                .contains("{\"sku\":\"KB-001\",\"quantity\":2}", "{\"sku\":\"MS-002\",\"quantity\":1}");
    }

    @Test
    void cancellingAnAlreadyCancelledOrderReturnsItWithoutReleasingOrPublishing() {
        UUID id = UUID.randomUUID();
        when(orders.findById(id)).thenReturn(Optional.of(order(id, OrderStatus.CANCELLED)));

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLED);

        verify(inventory, never()).release(any());
        verify(orders, never()).transition(any(), any(), any(), any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void losingAConcurrentCancellationPublishesNothing() {
        UUID id = UUID.randomUUID();
        when(orders.findById(id)).thenReturn(Optional.of(order(id, OrderStatus.CONFIRMED)),
                Optional.of(order(id, OrderStatus.CANCELLED)));
        when(inventory.release(id)).thenReturn(List.of(new Order.OrderLine("KB-001", 2)));
        when(orders.transition(any(), any(), any(), any())).thenReturn(false);

        assertThat(service.cancel(id).status()).isEqualTo(OrderStatus.CANCELLED);
        verify(outbox, never()).insert(any());
    }

    @Test
    void unknownOrderCannotBeCancelled() {
        UUID id = UUID.randomUUID();
        when(orders.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.cancel(id)).isInstanceOf(OrderService.OrderNotFoundException.class);
        verify(inventory, never()).release(any());
    }

    @Test
    void ordersThatWereNeverConfirmedCannotBeCancelled() {
        for (OrderStatus status : List.of(OrderStatus.PENDING, OrderStatus.REJECTED, OrderStatus.FAILED)) {
            UUID id = UUID.randomUUID();
            when(orders.findById(id)).thenReturn(Optional.of(order(id, status)));

            assertThatThrownBy(() -> service.cancel(id))
                    .as("cancel %s order", status)
                    .isInstanceOfSatisfying(OrderService.OrderNotCancellableException.class,
                            e -> assertThat(e.status()).isEqualTo(status));
        }
        verify(inventory, never()).release(any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void inventoryFailureLeavesTheOrderConfirmed() {
        UUID id = UUID.randomUUID();
        when(orders.findById(id)).thenReturn(Optional.of(order(id, OrderStatus.CONFIRMED)));
        when(inventory.release(id)).thenThrow(new InventoryUnavailableException("down", null));

        assertThatThrownBy(() -> service.cancel(id)).isInstanceOf(OrderService.CancellationFailedException.class);
        verify(orders, never()).transition(any(), any(), any(), any());
        verify(outbox, never()).insert(any());
    }

    @Test
    void duplicateSkusAreRejectedBeforeAnythingIsStored() {
        assertThatThrownBy(() -> service.create(List.of(new Order.OrderLine("KB-001", 1), new Order.OrderLine("KB-001", 2))))
                .isInstanceOf(OrderService.InvalidOrderException.class);
        verify(orders, never()).insertPending(any(), anyList(), any(), any());
        verify(orders, never()).updateStatus(any(), any(), isNull(), any());
    }
}
