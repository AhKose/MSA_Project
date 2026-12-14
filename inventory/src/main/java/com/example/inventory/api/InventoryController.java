package com.example.inventory.api;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.example.inventory.domain.Product;
import com.example.inventory.domain.ProductRepository;
import com.example.inventory.domain.Reservation;
import com.example.inventory.domain.ReservationService;

/** Implements contracts/openapi/inventory-api.yaml. */
@RestController
public class InventoryController {

    private final ProductRepository products;
    private final ReservationService reservations;

    public InventoryController(ProductRepository products, ReservationService reservations) {
        this.products = products;
        this.reservations = reservations;
    }

    @GetMapping("/api/products")
    public List<Product> listProducts() {
        return products.findAll();
    }

    @GetMapping("/api/products/{sku}")
    public Product getProduct(@PathVariable String sku) {
        return products.findBySku(sku)
                .orElseThrow(() -> new ApiExceptionHandler.NotFoundException("Product " + sku + " not found"));
    }

    /** Administrative bulk upsert of stock levels; used by the demo-data loader. Not exposed by the UI gateway. */
    @PutMapping("/api/products")
    public List<Product> upsertProducts(@RequestBody @NotEmpty @Size(max = 500) List<@Valid @NotNull StockLevelDto> body) {
        products.upsert(body.stream()
                .map(p -> new ProductRepository.StockLevel(p.sku(), p.name(), p.available(), p.description(),
                        p.imageUrl(), p.imageAlt()))
                .toList());
        return products.findAll();
    }

    @PostMapping("/api/reservations")
    public ResponseEntity<Reservation> reserve(@Valid @RequestBody ReservationRequest request) {
        ReservationService.Result result = reservations.reserve(request.orderId(), request.items().stream()
                .map(i -> new Reservation.Line(i.sku(), i.quantity()))
                .toList());
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status)
                .location(URI.create("/api/reservations/" + request.orderId()))
                .body(result.reservation());
    }

    /**
     * Releases the whole reservation of an order (internal; called by Orders when an order is cancelled).
     * 200 with the RELEASED reservation, both for the first release and for repeated calls; 404 if none exists.
     */
    @PostMapping("/api/reservations/{orderId}/release")
    public Reservation release(@PathVariable UUID orderId) {
        return reservations.release(orderId).reservation();
    }

    @GetMapping("/api/reservations/{orderId}")
    public Reservation getReservation(@PathVariable UUID orderId) {
        return reservations.find(orderId)
                .orElseThrow(() -> new ApiExceptionHandler.NotFoundException(
                        "No reservation exists for order " + orderId));
    }

    public record StockLevelDto(
            @NotBlank @Size(max = 64) @Pattern(regexp = "[A-Za-z0-9._-]+") String sku,
            @NotBlank @Size(max = 200) String name,
            @Min(0) @Max(1_000_000) int available,
            @Size(max = 2000) String description,
            @Size(max = 200) @Pattern(regexp = "/images/[A-Za-z0-9._/-]+",
                    message = "must be a path under /images/ served by the web layer") String imageUrl,
            @Size(max = 300) String imageAlt) {
    }

    public record ReservationRequest(
            @NotNull UUID orderId,
            @NotEmpty @Size(max = 20) List<@Valid @NotNull ReservationItem> items) {
    }

    public record ReservationItem(
            @NotBlank @Size(max = 64) String sku,
            @Min(1) @Max(1000) int quantity) {
    }
}
