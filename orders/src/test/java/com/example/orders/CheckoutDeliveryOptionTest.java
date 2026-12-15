package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.example.orders.api.ApiExceptionHandler;
import com.example.orders.api.CheckoutController;
import com.example.orders.api.OrderController;
import com.example.orders.api.OrderDtos;
import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderCancellationService;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.domain.OrderStatus;

/** The optional checkout field deliveryOption: default, both values, 400 before anything is stored or reserved. */
class CheckoutDeliveryOptionTest {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();
    private static final String ITEMS_AND_DETAILS = """
            "items":[{"sku":"KB-001","quantity":1}],
            "customer":{"name":"Ada Lovelace","email":"ada@example.com"},
            "deliveryAddress":{"line1":"1 Analytical Way","city":"London","postalCode":"NW1 6XE","country":"United Kingdom"}""";

    private OrderService service;
    private OrderRepository repository;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(OrderService.class);
        repository = mock(OrderRepository.class);
        when(service.create(anyList(), any(), any(DeliveryOption.class))).thenAnswer(inv -> new Order(UUID.randomUUID(),
                OrderStatus.CONFIRMED, null, Instant.now(), Instant.now(), List.of(new Order.OrderLine("KB-001", 1)),
                inv.getArgument(2)));
        mvc = MockMvcBuilders.standaloneSetup(new CheckoutController(service),
                        new OrderController(service, mock(OrderCancellationService.class), repository))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private org.springframework.test.web.servlet.ResultActions checkout(String deliveryOptionMember) throws Exception {
        return mvc.perform(post("/api/checkout").contentType(MediaType.APPLICATION_JSON)
                .content("{" + ITEMS_AND_DETAILS + deliveryOptionMember + "}"));
    }

    @Test
    void omittedOrNullSelectsStandardForExistingClients() throws Exception {
        checkout("").andExpect(status().isCreated()).andExpect(jsonPath("$.deliveryOption").value("STANDARD"));
        checkout(",\"deliveryOption\":null").andExpect(status().isCreated())
                .andExpect(jsonPath("$.deliveryOption").value("STANDARD"));
        verify(service, org.mockito.Mockito.times(2)).create(anyList(), any(), eq(DeliveryOption.STANDARD));
    }

    @ParameterizedTest
    @ValueSource(strings = {"STANDARD", "EXPRESS"})
    void bothOptionsAreAcceptedAndPassedOn(String option) throws Exception {
        checkout(",\"deliveryOption\":\"" + option + "\"").andExpect(status().isCreated())
                .andExpect(jsonPath("$.deliveryOption").value(option));
        verify(service).create(anyList(), any(), eq(DeliveryOption.valueOf(option)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"express\"", "\"OVERNIGHT\"", "\"\"", "\" EXPRESS\"", "7"})
    void explicitlyInvalidValueIs400BeforeAnythingIsReserved(String value) throws Exception {
        checkout(",\"deliveryOption\":" + value)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("urn:msa-v0:problem:invalid-order"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("deliveryOption"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value("Choose STANDARD or EXPRESS delivery"));
        verify(service, never()).create(anyList(), any(), any(DeliveryOption.class));
    }

    @Test
    void validatorReportsOnlyTheDeliveryOptionField() {
        var request = new CheckoutController.CheckoutRequest(List.of(new OrderDtos.OrderItem("KB-001", 1)),
                new CheckoutController.Customer("Ada", "ada@example.com"),
                new CheckoutController.DeliveryAddress("1 Way", null, "London", "NW1 6XE", "UK"), "FAST");
        assertThat(VALIDATOR.validate(request)).extracting(v -> v.getPropertyPath().toString()).containsExactly("deliveryOption");
    }

    @Test
    void orderLookupReturnsTheStoredOption() throws Exception {
        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.of(new Order(id, OrderStatus.CONFIRMED, null, Instant.now(),
                Instant.now(), List.of(new Order.OrderLine("KB-001", 1)), DeliveryOption.EXPRESS)));
        mvc.perform(get("/api/orders/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryOption").value("EXPRESS"));
    }

    @Test
    void legacyOrderCreationEndpointIsStandard() throws Exception {
        when(service.create(anyList())).thenReturn(new Order(UUID.randomUUID(), OrderStatus.CONFIRMED, null,
                Instant.now(), Instant.now(), List.of(new Order.OrderLine("KB-001", 1))));
        mvc.perform(post("/api/orders").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"sku\":\"KB-001\",\"quantity\":1}]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.deliveryOption").value("STANDARD"));
    }
}
