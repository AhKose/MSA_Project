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
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderService;
import com.example.orders.domain.OrderStatus;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService service;
    private final OrderRepository repository;

    public OrderController(OrderService service, OrderRepository repository) {
        this.service = service;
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

    @GetMapping("/{orderId}")
    public OrderDtos.OrderResponse get(@PathVariable UUID orderId) {
        return repository.findById(orderId)
                .map(OrderDtos.OrderResponse::from)
                .orElseThrow(() -> new ApiExceptionHandler.NotFoundException("Order " + orderId + " not found"));
    }

    @PostMapping("/{orderId}/cancel")
    public ResponseEntity<OrderDtos.OrderResponse> cancel(@PathVariable UUID orderId) {
        Order order = service.cancel(orderId)
                .orElseThrow(() -> new ApiExceptionHandler.NotFoundException("Order " + orderId + " not found"));
        var response = OrderDtos.OrderResponse.from(order);
        return order.status() == OrderStatus.CANCELLATION_PENDING
                ? ResponseEntity.accepted().body(response)
                : ResponseEntity.ok(response);
    }
}
