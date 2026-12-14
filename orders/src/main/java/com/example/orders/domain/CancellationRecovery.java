package com.example.orders.domain;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.orders.OrdersProperties;

/**
 * Completes accepted cancellations whose release Inventory has not confirmed yet (it was unavailable, or its answer
 * was lost). Driven only by the Orders database ({@code order_cancellations}), so it resumes after an Orders restart.
 * Each due row is claimed with backoff ({@link CancellationRepository#claimDue}) and its release is retried through
 * {@link OrderCancellationService#attemptRelease}; Inventory's release is idempotent, and completion is a conditional
 * status change, so retries never release stock twice or publish a second order.cancelled.v1.
 */
@Component
public class CancellationRecovery {

    private static final Logger log = LoggerFactory.getLogger(CancellationRecovery.class);

    private final CancellationRepository cancellations;
    private final OrderCancellationService service;
    private final OrdersProperties.CancellationRetry retry;
    private final Clock clock;

    public CancellationRecovery(CancellationRepository cancellations, OrderCancellationService service,
                                OrdersProperties props) {
        this.cancellations = cancellations;
        this.service = service;
        this.retry = props.cancellationRetry();
        this.clock = Clock.systemUTC();
    }

    @Scheduled(fixedDelayString = "${orders.cancellation-retry.poll-interval:1s}",
            initialDelayString = "${orders.cancellation-retry.poll-interval:1s}")
    public void retryDue() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<UUID> due = cancellations.claimDue(now, retry.batchSize(), retry.initialDelay(), retry.maxDelay());
        for (UUID orderId : due) {
            try {
                Order order = service.attemptRelease(orderId);
                if (order.status() == OrderStatus.CANCELLED) {
                    log.info("Recovered pending cancellation of order {}", orderId);
                }
            } catch (RuntimeException e) {
                // e.g. the Orders database is briefly unavailable; the row stays due and is retried later.
                log.warn("Retrying cancellation of order {} failed: {}", orderId, e.getMessage());
            }
        }
    }
}
