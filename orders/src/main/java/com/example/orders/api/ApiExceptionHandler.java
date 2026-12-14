package com.example.orders.api;

import java.net.URI;
import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.example.orders.domain.OrderService;

/** Maps failures to RFC 9457 problem details, as documented in contracts/openapi/orders-api.yaml. */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    static final URI INSUFFICIENT_STOCK = URI.create("urn:msa-v0:problem:insufficient-stock");
    static final URI UNKNOWN_PRODUCT = URI.create("urn:msa-v0:problem:unknown-product");
    static final URI INVALID_ORDER = URI.create("urn:msa-v0:problem:invalid-order");
    static final URI INVENTORY_UNAVAILABLE = URI.create("urn:msa-v0:problem:inventory-unavailable");
    static final URI NOT_FOUND = URI.create("urn:msa-v0:problem:not-found");
    static final URI ORDER_NOT_CANCELLABLE = URI.create("urn:msa-v0:problem:order-not-cancellable");

    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    @ExceptionHandler(OrderService.InsufficientStockException.class)
    ProblemDetail insufficientStock(OrderService.InsufficientStockException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "At least one item does not have enough available stock. Nothing was reserved.");
        p.setType(INSUFFICIENT_STOCK);
        p.setTitle("Insufficient stock");
        p.setProperty("orderId", e.orderId());
        p.setProperty("orderStatus", "REJECTED");
        p.setProperty("shortages", e.shortages());
        return p;
    }

    @ExceptionHandler(OrderService.UnknownProductException.class)
    ProblemDetail unknownProduct(OrderService.UnknownProductException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT,
                "The order references products that do not exist. Nothing was reserved.");
        p.setType(UNKNOWN_PRODUCT);
        p.setTitle("Unknown product");
        p.setProperty("orderId", e.orderId());
        p.setProperty("orderStatus", "REJECTED");
        p.setProperty("unknownSkus", e.unknownSkus());
        return p;
    }

    @ExceptionHandler(OrderService.InvalidOrderException.class)
    ProblemDetail invalidOrder(OrderService.InvalidOrderException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
        p.setType(INVALID_ORDER);
        p.setTitle("Invalid order");
        return p;
    }

    @ExceptionHandler(OrderService.OrderFailedException.class)
    ProblemDetail inventoryUnavailable(OrderService.OrderFailedException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "Inventory could not be reached. The order was marked FAILED; retry with a new order.");
        p.setType(INVENTORY_UNAVAILABLE);
        p.setTitle("Inventory unavailable");
        p.setProperty("orderId", e.orderId());
        p.setProperty("orderStatus", "FAILED");
        return p;
    }

    @ExceptionHandler(OrderService.OrderNotCancellableException.class)
    ProblemDetail notCancellable(OrderService.OrderNotCancellableException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "Only confirmed orders can be cancelled. This order was never confirmed, so nothing was reserved.");
        p.setType(ORDER_NOT_CANCELLABLE);
        p.setTitle("Order not cancellable");
        p.setProperty("orderId", e.orderId());
        p.setProperty("orderStatus", e.status().name());
        return p;
    }

    @ExceptionHandler(OrderService.CancellationUnavailableException.class)
    ProblemDetail cancellationUnavailable(OrderService.CancellationUnavailableException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "Inventory could not release the reservation. The order was not cancelled and is still CONFIRMED; "
                        + "retry the cancellation.");
        p.setType(INVENTORY_UNAVAILABLE);
        p.setTitle("Inventory unavailable");
        p.setProperty("orderId", e.orderId());
        p.setProperty("orderStatus", "CONFIRMED");
        return p;
    }

    @ExceptionHandler(OrderService.OrderNotFoundException.class)
    ProblemDetail orderNotFound(OrderService.OrderNotFoundException e) {
        return notFound(new NotFoundException(e.getMessage()));
    }

    @ExceptionHandler(NotFoundException.class)
    ProblemDetail notFound(NotFoundException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
        p.setType(NOT_FOUND);
        p.setTitle("Not found");
        return p;
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "The request body is invalid.");
        p.setType(INVALID_ORDER);
        p.setTitle("Invalid order");
        List<org.springframework.validation.FieldError> fieldErrors = ex.getBindingResult().getFieldErrors().stream()
                .sorted(java.util.Comparator.comparing(org.springframework.validation.FieldError::getField))
                .toList();
        // "errors" (strings) is the original v0 format; "fieldErrors" adds a structured form the checkout UI
        // maps onto its inputs, e.g. {"field": "customer.email", "message": "Enter a valid email address..."}.
        p.setProperty("errors", fieldErrors.stream().map(f -> f.getField() + ": " + f.getDefaultMessage()).toList());
        p.setProperty("fieldErrors", fieldErrors.stream()
                .map(f -> java.util.Map.of("field", f.getField(), "message", String.valueOf(f.getDefaultMessage())))
                .toList());
        return ResponseEntity.badRequest().body(p);
    }
}
