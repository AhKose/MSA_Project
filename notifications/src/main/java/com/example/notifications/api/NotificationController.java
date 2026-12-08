package com.example.notifications.api;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;

/** Implements contracts/openapi/notifications-api.yaml. */
@RestController
public class NotificationController {

    private final NotificationRepository repository;

    public NotificationController(NotificationRepository repository) {
        this.repository = repository;
    }

    /** Notifications for one order (empty list while the event has not been processed yet). */
    @GetMapping("/api/notifications")
    public List<Notification> list(@RequestParam(required = false) UUID orderId) {
        return orderId != null ? repository.findByOrderId(orderId) : repository.findLatest(50);
    }

    @GetMapping("/api/notifications/{id}")
    public Notification get(@PathVariable UUID id) {
        return repository.findById(id).orElseThrow(() -> new NotFound(id));
    }

    static class NotFound extends RuntimeException {
        NotFound(UUID id) {
            super("Notification " + id + " not found");
        }
    }

    @ExceptionHandler(NotFound.class)
    ProblemDetail notFound(NotFound e) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
        p.setType(URI.create("urn:msa-v0:problem:not-found"));
        p.setTitle("Not found");
        return p;
    }
}
