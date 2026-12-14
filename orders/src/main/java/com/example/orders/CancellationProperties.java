package com.example.orders;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Retry settings of the full-cancellation recovery (prefix {@code orders.cancellation}).
 *
 * @param retryInitialDelay delay after the first failed release attempt; doubles after each further failure
 * @param retryMaxDelay     upper bound of the delay between attempts
 * @param attemptLease      how long a claimed attempt is protected from being claimed again; must exceed the
 *                          worst-case duration of one Inventory call (connect + read timeout)
 * @param batchSize         pending cancellations retried per recovery run
 */
@ConfigurationProperties(prefix = "orders.cancellation")
public record CancellationProperties(
        @DefaultValue("1s") Duration retryInitialDelay,
        @DefaultValue("10s") Duration retryMaxDelay,
        @DefaultValue("10s") Duration attemptLease,
        @DefaultValue("20") int batchSize) {
}
