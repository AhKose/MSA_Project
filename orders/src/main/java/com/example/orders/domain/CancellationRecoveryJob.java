package com.example.orders.domain;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.example.orders.CancellationProperties;

/**
 * Completes accepted cancellations whose release Inventory has not confirmed yet: Inventory was unavailable,
 * or it applied the release but its answer never reached Orders. The state lives in {@code order_cancellations},
 * so pending cancellations are picked up again after an Orders restart.
 */
@Component
public class CancellationRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(CancellationRecoveryJob.class);

    private final CancellationRepository cancellations;
    private final OrderCancellationService service;
    private final CancellationProperties props;
    private final Clock clock = Clock.systemUTC();

    public CancellationRecoveryJob(CancellationRepository cancellations, OrderCancellationService service,
                                   CancellationProperties props) {
        this.cancellations = cancellations;
        this.service = service;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${orders.cancellation.poll-interval-ms:1000}",
            initialDelayString = "${orders.cancellation.initial-delay-ms:1000}")
    public void recoverPending() {
        runOnce();
    }

    /** @return the number of pending cancellations attempted in this run */
    public int runOnce() {
        Instant now = clock.instant();
        List<UUID> due = cancellations.claimDue(now, now.plus(props.attemptLease()), props.batchSize());
        for (UUID orderId : due) {
            try {
                service.attemptRelease(orderId);
            } catch (RuntimeException e) {
                // e.g. the Orders database is briefly unavailable; the lease expires and the row is retried.
                log.error("Recovery attempt for cancelled order {} failed: {}", orderId, e.toString());
            }
        }
        return due.size();
    }
}
