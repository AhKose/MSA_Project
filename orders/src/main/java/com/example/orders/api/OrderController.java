package com.example.orders.api;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.orders.domain.Order;
import com.example.orders.domain.OrderCancellationService;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.domain.OrderStatus;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService service;
    private final OrderCancellationService cancellation;
    private final OrderRepository repository;

    public OrderController(OrderService service, OrderCancellationService cancellation, OrderRepository repository) {
        this.service = service;
        this.cancellation = cancellation;
        this.repository = repository;
    }

    @PostMapping
    public ResponseEntity<OrderDtos.OrderResponse> create(@Valid @RequestBody OrderDtos.CreateOrderRequest request) {
        Order order = service.create(request.items().stream()
                .map(i -> new Order.OrderLine(i.sku().trim(), i.quantity()))
                .toList());
        return ResponseEntity.created(URI.create("/api/orders/" + order.id()))
                .body(OrderDtos.OrderResponse.from(order));
    }

    /**
     * Full cancellation of a confirmed order. No request body.
     * 200 with status CANCELLED once Inventory has confirmed the release (now or by an earlier request or recovery);
     * 202 with status CANCELLATION_PENDING when the cancellation is accepted durably but the release is not confirmed
     * yet (Inventory unavailable or its answer lost). Orders then completes it automatically.
     */
    @PostMapping("/{orderId}/cancel")
    public ResponseEntity<OrderDtos.OrderResponse> cancel(@PathVariable UUID orderId) {
        Order order = cancellation.cancel(orderId);
        OrderDtos.OrderResponse body = OrderDtos.OrderResponse.from(order);
        if (order.status() == OrderStatus.CANCELLATION_PENDING) {
            return ResponseEntity.accepted().location(URI.create("/api/orders/" + orderId)).body(body);
        }
        return ResponseEntity.ok(body);
    }

    @GetMapping("/{orderId}")
    public OrderDtos.OrderResponse get(@PathVariable UUID orderId) {
        return repository.findById(orderId)
                .map(OrderDtos.OrderResponse::from)
                .orElseThrow(() -> new ApiExceptionHandler.NotFoundException("Order " + orderId + " not found"));
    }
}
