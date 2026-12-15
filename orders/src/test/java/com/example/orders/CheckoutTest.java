package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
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
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import com.example.orders.api.CheckoutController;
import com.example.orders.api.OrderDtos;
import com.example.orders.domain.DeliveryDetails;
import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.domain.OrderStatus;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.ReservationOutcome;
import com.example.orders.outbox.OutboxRepository;

class CheckoutTest {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    private static CheckoutController.CheckoutRequest request(String name, String email, String line1, String city,
                                                              String postalCode, String country) {
        return new CheckoutController.CheckoutRequest(
                List.of(new OrderDtos.OrderItem("KB-001", 1)),
                new CheckoutController.Customer(name, email),
                new CheckoutController.DeliveryAddress(line1, null, city, postalCode, country), null);
    }

    private static Set<String> invalidFields(Object request) {
        return VALIDATOR.validate(request).stream()
                .map(v -> v.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    @Test
    void validCheckoutPassesValidation() {
        assertThat(invalidFields(request("Ada Lovelace", "ada@example.com", "1 Analytical Way", "London",
                "NW1 6XE", "United Kingdom"))).isEmpty();
    }

    @Test
    void blankContactAndAddressFieldsAreRejected() {
        assertThat(invalidFields(request(" ", "", "", "", "", "")))
                .containsExactlyInAnyOrder("customer.name", "customer.email", "deliveryAddress.line1",
                        "deliveryAddress.city", "deliveryAddress.postalCode", "deliveryAddress.country");
    }

    @Test
    void malformedEmailAndPostalCodeAreRejected() {
        assertThat(invalidFields(request("Ada", "ada@localhost", "1 Way", "London", "!!", "UK")))
                .containsExactlyInAnyOrder("customer.email", "deliveryAddress.postalCode");
        assertThat(invalidFields(request("Ada", "not-an-email", "1 Way", "London", "12345", "UK")))
                .containsExactly("customer.email");
    }

    @Test
    void blankFieldsReportExactlyOneRequiredMessage() {
        var violations = VALIDATOR.validate(request("Ada", "", "1 Way", "London", "", "UK"));
        assertThat(violations).extracting(v -> v.getPropertyPath() + ": " + v.getMessage())
                .containsExactlyInAnyOrder("customer.email: Enter your email address",
                        "deliveryAddress.postalCode: Enter the postal code");
    }

    @Test
    void missingSectionsAreRejected() {
        var r = new CheckoutController.CheckoutRequest(List.of(), null, null, null);
        assertThat(invalidFields(r)).containsExactlyInAnyOrder("items", "customer", "deliveryAddress");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deliveryDetailsAreStoredButNeverPutIntoTheEvent() {
        OrderRepository orders = mock(OrderRepository.class);
        OutboxRepository outbox = mock(OutboxRepository.class);
        InventoryClient inventory = mock(InventoryClient.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        when(inventory.reserve(any(), anyList())).thenReturn(new ReservationOutcome.Reserved());
        when(orders.findById(any())).thenAnswer(inv -> Optional.of(new Order(inv.getArgument(0), OrderStatus.CONFIRMED,
                null, Instant.now(), Instant.now(), List.of(new Order.OrderLine("KB-001", 1)), DeliveryOption.EXPRESS)));
        OrderService service = new OrderService(orders, outbox, inventory, tx, JsonMapper.builder().build());

        DeliveryDetails delivery = new DeliveryDetails("Ada Lovelace", "ada@example.com", "1 Analytical Way", null,
                "London", "NW1 6XE", "United Kingdom");
        Order order = service.create(List.of(new Order.OrderLine("KB-001", 1)), delivery, DeliveryOption.EXPRESS);

        verify(orders).insertPending(eq(order.id()), anyList(), eq(delivery), eq(DeliveryOption.EXPRESS), any());
        ArgumentCaptor<OutboxRepository.OutboxMessage> event = ArgumentCaptor.forClass(OutboxRepository.OutboxMessage.class);
        verify(outbox, times(2)).insert(event.capture());
        assertThat(event.getAllValues()).allSatisfy(message -> assertThat(message.payload())
                .doesNotContain("ada@example.com", "Ada Lovelace", "Analytical", "NW1 6XE"));
    }
}
