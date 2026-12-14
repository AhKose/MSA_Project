package com.example.orders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.example.orders.api.ApiExceptionHandler;
import com.example.orders.api.OrderController;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderCancellationService;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.domain.OrderStatus;

/** HTTP mapping of POST /api/orders/{orderId}/cancel (200/202/404/409, problem types, unchanged order shape). */
class OrderCancelHttpTest {

    private OrderCancellationService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(OrderCancellationService.class);
        mvc = MockMvcBuilders.standaloneSetup(
                        new OrderController(mock(OrderService.class), service, mock(OrderRepository.class)))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void cancelledOrderIsReturnedInTheExistingOrderShape() throws Exception {
        UUID id = UUID.randomUUID();
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        when(service.cancel(id)).thenReturn(new Order(id, OrderStatus.CANCELLED, null, t.minusSeconds(60), t,
                List.of(new Order.OrderLine("KB-001", 2))));

        mvc.perform(post("/api/orders/{id}/cancel", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(id.toString()))
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.rejectionReason").doesNotExist())
                .andExpect(jsonPath("$.createdAt").exists())
                .andExpect(jsonPath("$.updatedAt").exists())
                .andExpect(jsonPath("$.items[0].sku").value("KB-001"))
                .andExpect(jsonPath("$.items[0].quantity").value(2));
    }

    @Test
    void unknownOrderIs404() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.cancel(id)).thenThrow(new OrderCancellationService.OrderNotFoundException(id));

        mvc.perform(post("/api/orders/{id}/cancel", id))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:msa-v0:problem:not-found"));
    }

    @Test
    void neverConfirmedOrderIs409() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.cancel(id)).thenThrow(new OrderCancellationService.OrderNotCancellableException(id, OrderStatus.REJECTED));

        mvc.perform(post("/api/orders/{id}/cancel", id))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:msa-v0:problem:order-not-cancellable"))
                .andExpect(jsonPath("$.orderId").value(id.toString()))
                .andExpect(jsonPath("$.orderStatus").value("REJECTED"));
    }

    @Test
    void unconfirmedReleaseIs202WithThePendingOrderInTheSameShape() throws Exception {
        UUID id = UUID.randomUUID();
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        when(service.cancel(id)).thenReturn(new Order(id, OrderStatus.CANCELLATION_PENDING, null, t.minusSeconds(60), t,
                List.of(new Order.OrderLine("KB-001", 2))));

        mvc.perform(post("/api/orders/{id}/cancel", id))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/api/orders/" + id))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.orderId").value(id.toString()))
                .andExpect(jsonPath("$.status").value("CANCELLATION_PENDING"))
                .andExpect(jsonPath("$.items[0].sku").value("KB-001"));
    }
}
