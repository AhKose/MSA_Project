package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
import com.example.orders.domain.DeliveryOption;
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
                null, Instant.now(), Instant.now(), List.of(new Order.OrderLine("KB-001", 2)), DeliveryOption.STANDARD)));

        Order order = service.create(List.of(new Order.OrderLine("KB-001", 2)));

        assertThat(order.status()).isEqualTo(OrderStatus.CONFIRMED);
        ArgumentCaptor<OutboxRepository.OutboxMessage> captor = ArgumentCaptor.forClass(OutboxRepository.OutboxMessage.class);
        verify(outbox, times(2)).insert(captor.capture());
        assertThat(captor.getAllValues()).extracting(OutboxRepository.OutboxMessage::routingKey)
                .containsExactly("order.created.v1", "order.created.v2");
        assertThat(captor.getAllValues()).extracting(OutboxRepository.OutboxMessage::eventId).doesNotHaveDuplicates();
        assertThat(captor.getAllValues()).extracting(OutboxRepository.OutboxMessage::aggregateId).containsOnly(order.id());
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

    @Test
    void unknownReleaseOutcomeStaysPendingUntilRecoveryConfirmsIt() {
        UUID orderId = UUID.randomUUID();
        Instant createdAt = Instant.now();
        var lines = List.of(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1));
        var confirmed = new Order(orderId, OrderStatus.CONFIRMED, null, createdAt, createdAt, lines, DeliveryOption.EXPRESS);
        var pending = new Order(orderId, OrderStatus.CANCELLATION_PENDING, null, createdAt, createdAt, lines, DeliveryOption.EXPRESS);
        when(orders.findByIdForUpdate(orderId)).thenReturn(Optional.of(confirmed), Optional.of(pending));
        when(orders.findPendingCancellationIds()).thenReturn(List.of(orderId));
        when(inventory.release(orderId)).thenThrow(new InventoryUnavailableException("timeout", null)).thenReturn(lines);

        Order accepted = service.cancel(orderId);
        assertThat(accepted.status()).isEqualTo(OrderStatus.CANCELLATION_PENDING);
        verify(orders).updateStatus(orderId, OrderStatus.CANCELLATION_PENDING, null, accepted.updatedAt());
        assertThat(service.cancel(orderId)).isEqualTo(pending);
        verify(inventory).release(orderId);
        verify(orders, never()).updateStatus(eq(orderId), eq(OrderStatus.CANCELLED), isNull(), any());
        verify(outbox, never()).insert(any());

        service.recoverPendingCancellations();
        verify(inventory, times(2)).release(orderId);
        verify(orders).updateStatus(eq(orderId), eq(OrderStatus.CANCELLED), isNull(), any());
        verify(outbox).insert(any());
    }

    @Test
    void duplicateSkusAreRejectedBeforeAnythingIsStored() {
        assertThatThrownBy(() -> service.create(List.of(new Order.OrderLine("KB-001", 1), new Order.OrderLine("KB-001", 2))))
                .isInstanceOf(OrderService.InvalidOrderException.class);
        verify(orders, never()).insertPending(any(), anyList(), any(), any(), any());
        verify(orders, never()).updateStatus(any(), any(), isNull(), any());
    }
}
