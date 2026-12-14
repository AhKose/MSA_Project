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

    @GetMapping("/{orderId}")
    public OrderDtos.OrderResponse get(@PathVariable UUID orderId) {
        return repository.findById(orderId)
                .map(OrderDtos.OrderResponse::from)
                .orElseThrow(() -> new ApiExceptionHandler.NotFoundException("Order " + orderId + " not found"));
    }

    /**
     * Full cancellation of a confirmed order. No request body.
     * <ul>
     *   <li>200 with the CANCELLED order when Inventory has confirmed the release (in this request or earlier);</li>
     *   <li>202 with the CANCELLATION_PENDING order when the cancellation is accepted durably but Inventory's
     *       release is not confirmed yet (unavailable, or its answer was lost). Orders completes it on its own;
     *       repeating the request meanwhile returns 202 again;</li>
     *   <li>404 unknown order, 409 order never confirmed.</li>
     * </ul>
     */
    @PostMapping("/{orderId}/cancel")
    public ResponseEntity<OrderDtos.OrderResponse> cancel(@PathVariable UUID orderId) {
        Order order = cancellation.cancel(orderId);
        OrderDtos.OrderResponse body = OrderDtos.OrderResponse.from(order);
        if (order.status() == OrderStatus.CANCELLED) {
            return ResponseEntity.ok(body);
        }
        // Accepted, not finished: the order resource shows when it is.
        return ResponseEntity.accepted().location(URI.create("/api/orders/" + orderId)).body(body);
    }
}
