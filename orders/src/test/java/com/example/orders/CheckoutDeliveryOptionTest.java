package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.api.CheckoutController;
import com.example.orders.domain.DeliveryDetails;
import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.domain.OrderStatus;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.ReservationOutcome;
import com.example.orders.outbox.OutboxRepository;

/** Optional top-level {@code deliveryOption} of {@code POST /api/checkout}. */
class CheckoutDeliveryOptionTest {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String body(String deliveryOptionMember) {
        return """
                {"items":[{"sku":"KB-001","quantity":1}],
                 "customer":{"name":"Ada","email":"ada@example.com"},
                 "deliveryAddress":{"line1":"1 Way","city":"London","postalCode":"NW1 6XE","country":"UK"}%s}"""
                .formatted(deliveryOptionMember);
    }

    private static Set<String> invalidFields(CheckoutController.CheckoutRequest r) {
        return VALIDATOR.validate(r).stream().map(v -> v.getPropertyPath().toString()).collect(Collectors.toSet());
    }

    @Test
    void omittedDeliveryOptionIsValidAndSelectsStandard() {
        CheckoutController.CheckoutRequest r = JSON.readValue(body(""), CheckoutController.CheckoutRequest.class);

        assertThat(r.deliveryOption()).isNull();
        assertThat(invalidFields(r)).isEmpty();
        assertThat(deliveryOptionStoredFor(r)).isEqualTo(DeliveryOption.STANDARD);
    }

    @ParameterizedTest
    @EnumSource(DeliveryOption.class)
    void explicitDeliveryOptionIsAcceptedAndStored(DeliveryOption option) {
        CheckoutController.CheckoutRequest r = JSON.readValue(body(",\"deliveryOption\":\"" + option + "\""),
                CheckoutController.CheckoutRequest.class);

        assertThat(invalidFields(r)).isEmpty();
        assertThat(deliveryOptionStoredFor(r)).isEqualTo(option);
    }

    @ParameterizedTest
    @ValueSource(strings = {"OVERNIGHT", "express", "Express", "", " EXPRESS", "STANDARD "})
    void anyOtherValueIsRejectedOnTheDeliveryOptionField(String value) {
        CheckoutController.CheckoutRequest r = JSON.readValue(body(",\"deliveryOption\":\"" + value + "\""),
                CheckoutController.CheckoutRequest.class);

        assertThat(invalidFields(r)).containsExactly("deliveryOption");
    }

    @Test
    void requestsWithoutTheMemberStillConstruct() {
        // Existing callers (e.g. CheckoutTest) build the request without a delivery option.
        var r = new CheckoutController.CheckoutRequest(List.of(new com.example.orders.api.OrderDtos.OrderItem("KB-001", 1)),
                new CheckoutController.Customer("Ada", "ada@example.com"),
                new CheckoutController.DeliveryAddress("1 Way", null, "London", "NW1 6XE", "UK"));
        assertThat(r.deliveryOption()).isNull();
    }

    @ParameterizedTest
    @EnumSource(DeliveryOption.class)
    @SuppressWarnings("unchecked")
    void confirmedCheckoutPublishesV1WithoutAndV2WithTheDeliveryOption(DeliveryOption option) {
        OrderRepository orders = mock(OrderRepository.class);
        OutboxRepository outbox = mock(OutboxRepository.class);
        InventoryClient inventory = mock(InventoryClient.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.Reserved());
        when(orders.findById(any())).thenAnswer(inv -> Optional.of(new Order(inv.getArgument(0), OrderStatus.CONFIRMED,
                null, Instant.now(), Instant.now(), List.of(new Order.OrderLine("KB-001", 1)), option)));
        OrderService service = new OrderService(orders, outbox, inventory, tx, JsonMapper.builder().build());

        Order order = service.create(List.of(new Order.OrderLine("KB-001", 1)), new DeliveryDetails("Ada Lovelace",
                "ada@example.com", "1 Analytical Way", null, "London", "NW1 6XE", "United Kingdom", option));

        ArgumentCaptor<OutboxRepository.OutboxMessage> events = ArgumentCaptor.forClass(OutboxRepository.OutboxMessage.class);
        verify(outbox, times(2)).insert(events.capture());
        var byKey = events.getAllValues().stream()
                .collect(Collectors.toMap(OutboxRepository.OutboxMessage::routingKey, m -> m));
        assertThat(byKey).containsOnlyKeys("order.created.v1", "order.created.v2");
        assertThat(byKey.get("order.created.v1").payload()).doesNotContain("deliveryOption");
        assertThat(byKey.get("order.created.v1").eventVersion()).isEqualTo(1);
        assertThat(byKey.get("order.created.v2").payload()).contains("\"deliveryOption\":\"" + option + "\"");
        assertThat(byKey.get("order.created.v2").eventVersion()).isEqualTo(2);
        assertThat(byKey.values()).allSatisfy(m -> {
            assertThat(m.aggregateId()).isEqualTo(order.id());
            assertThat(m.eventType()).isEqualTo("order.created");
        });
        assertThat(byKey.get("order.created.v1").eventId()).isNotEqualTo(byKey.get("order.created.v2").eventId());
    }

    /** The option that reaches the repository when the controller handles this (already validated) request. */
    @SuppressWarnings("unchecked")
    private static DeliveryOption deliveryOptionStoredFor(CheckoutController.CheckoutRequest r) {
        OrderRepository orders = mock(OrderRepository.class);
        InventoryClient inventory = mock(InventoryClient.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.Reserved());
        when(orders.findById(any())).thenAnswer(inv -> Optional.of(new Order(inv.getArgument(0), OrderStatus.CONFIRMED,
                null, Instant.now(), Instant.now(), List.of(new Order.OrderLine("KB-001", 1)))));
        OrderService service = new OrderService(orders, mock(OutboxRepository.class), inventory, tx,
                JsonMapper.builder().build());

        new CheckoutController(service).checkout(r);

        ArgumentCaptor<DeliveryDetails> details = ArgumentCaptor.forClass(DeliveryDetails.class);
        verify(orders).insertPending(any(), anyList(), details.capture(), any());
        return details.getValue().deliveryOption();
    }
}
