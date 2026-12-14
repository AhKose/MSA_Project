package com.example.inventory.api;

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
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.example.inventory.domain.ReservationService;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    @ExceptionHandler(ReservationService.InsufficientStockException.class)
    ProblemDetail insufficientStock(ReservationService.InsufficientStockException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "At least one item does not have enough available stock. Nothing was reserved.");
        p.setType(URI.create("urn:msa-v0:problem:insufficient-stock"));
        p.setTitle("Insufficient stock");
        p.setProperty("orderId", e.orderId());
        p.setProperty("shortages", e.shortages());
        return p;
    }

    @ExceptionHandler(ReservationService.UnknownProductsException.class)
    ProblemDetail unknownProducts(ReservationService.UnknownProductsException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT,
                "The reservation references products that do not exist. Nothing was reserved.");
        p.setType(URI.create("urn:msa-v0:problem:unknown-product"));
        p.setTitle("Unknown product");
        p.setProperty("unknownSkus", e.unknownSkus());
        return p;
    }

    @ExceptionHandler(ReservationService.ReservationConflictException.class)
    ProblemDetail reservationConflict(ReservationService.ReservationConflictException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
        p.setType(URI.create("urn:msa-v0:problem:reservation-conflict"));
        p.setTitle("Reservation conflict");
        return p;
    }

    @ExceptionHandler(ReservationService.ReservationNotFoundException.class)
    ProblemDetail reservationNotFound(ReservationService.ReservationNotFoundException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
        p.setType(URI.create("urn:msa-v0:problem:not-found"));
        p.setTitle("Not found");
        return p;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
        p.setType(URI.create("urn:msa-v0:problem:invalid-request"));
        p.setTitle("Invalid request");
        return p;
    }

    @ExceptionHandler(NotFoundException.class)
    ProblemDetail notFound(NotFoundException e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
        p.setType(URI.create("urn:msa-v0:problem:not-found"));
        p.setTitle("Not found");
        return p;
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        List<String> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .toList();
        return ResponseEntity.badRequest().body(invalid(errors));
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
                                                                            HttpHeaders headers,
                                                                            HttpStatusCode status,
                                                                            WebRequest request) {
        List<String> errors = ex.getAllErrors().stream().map(e -> String.valueOf(e.getDefaultMessage())).toList();
        return ResponseEntity.badRequest().body(invalid(errors));
    }

    private static ProblemDetail invalid(List<String> errors) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "The request body is invalid.");
        p.setType(URI.create("urn:msa-v0:problem:invalid-request"));
        p.setTitle("Invalid request");
        p.setProperty("errors", errors);
        return p;
    }
}
