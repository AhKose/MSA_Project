package com.example.orders.api;

import java.net.URI;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.example.orders.domain.DeliveryDetails;
import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderService;

/**
 * Storefront checkout: the existing order creation (same {@link OrderService#create} workflow, same reservation,
 * same order.created.v1 event) plus validated contact and delivery details that stay in Orders.
 */
@RestController
public class CheckoutController {

    private final OrderService service;

    public CheckoutController(OrderService service) {
        this.service = service;
    }

    @PostMapping("/api/checkout")
    public ResponseEntity<OrderDtos.OrderResponse> checkout(@Valid @RequestBody CheckoutRequest request) {
        Order order = service.create(
                request.items().stream().map(i -> new Order.OrderLine(i.sku().trim(), i.quantity())).toList(),
                request.toDeliveryDetails());
        return ResponseEntity.created(URI.create("/api/orders/" + order.id()))
                .body(OrderDtos.OrderResponse.from(order));
    }

    /**
     * @param deliveryOption optional, {@code STANDARD} or {@code EXPRESS} (exact, case-sensitive). Omitted (or null)
     *                       selects STANDARD, so existing clients keep working. Any other value fails validation:
     *                       400 before anything is stored or reserved.
     */
    public record CheckoutRequest(
            @NotEmpty @Size(max = 20) List<OrderDtos.@Valid @NotNull OrderItem> items,
            @NotNull @Valid Customer customer,
            @NotNull @Valid DeliveryAddress deliveryAddress,
            @Pattern(regexp = "STANDARD|EXPRESS", message = "Choose STANDARD or EXPRESS delivery")
            String deliveryOption) {

        /** Request without a delivery option (as sent by clients from before Orders API 1.4.0). */
        public CheckoutRequest(List<OrderDtos.OrderItem> items, Customer customer, DeliveryAddress deliveryAddress) {
            this(items, customer, deliveryAddress, null);
        }

        DeliveryDetails toDeliveryDetails() {
            String line2 = deliveryAddress.line2() == null || deliveryAddress.line2().isBlank()
                    ? null : deliveryAddress.line2().trim();
            return new DeliveryDetails(customer.name().trim(), customer.email().trim(),
                    deliveryAddress.line1().trim(), line2, deliveryAddress.city().trim(),
                    deliveryAddress.postalCode().trim(), deliveryAddress.country().trim(), selectedDeliveryOption());
        }

        DeliveryOption selectedDeliveryOption() {
            return deliveryOption == null ? DeliveryOption.STANDARD : DeliveryOption.valueOf(deliveryOption);
        }
    }

    public record Customer(
            @NotBlank(message = "Enter your name") @Size(max = 100, message = "Use at most 100 characters") String name,
            @NotBlank(message = "Enter your email address")
            @Size(max = 254, message = "Use at most 254 characters")
            // Blank input is reported once, by @NotBlank; the format checks below accept it.
            @Email(regexp = "^\\s*$|^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", message = "Enter a valid email address, like name@example.com")
            String email) {
    }

    public record DeliveryAddress(
            @NotBlank(message = "Enter the street address") @Size(max = 200, message = "Use at most 200 characters") String line1,
            @Size(max = 200, message = "Use at most 200 characters") String line2,
            @NotBlank(message = "Enter the city") @Size(max = 100, message = "Use at most 100 characters") String city,
            @NotBlank(message = "Enter the postal code")
            @Pattern(regexp = "^\\s*$|^\\s*[A-Za-z0-9][A-Za-z0-9 -]{1,11}\\s*$",
                    message = "Enter a postal code of 2 to 12 letters, digits, spaces or hyphens")
            String postalCode,
            @NotBlank(message = "Enter the country") @Size(max = 100, message = "Use at most 100 characters") String country) {
    }
}
