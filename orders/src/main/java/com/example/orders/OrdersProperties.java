package com.example.orders;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param inventoryBaseUrl   base URL of the Inventory service HTTP API
 * @param inventoryTimeout   connect and read timeout for calls to Inventory
 * @param eventsExchange     RabbitMQ exchange that order events are published to
 * @param cancellationRetry  how pending cancellations are retried against Inventory
 */
@ConfigurationProperties(prefix = "orders")
public record OrdersProperties(String inventoryBaseUrl, Duration inventoryTimeout, String eventsExchange,
                               @DefaultValue CancellationRetry cancellationRetry) {

    /**
     * @param pollInterval how often the recovery job looks for due pending cancellations
     * @param initialDelay delay before the first retry; doubled per attempt
     * @param maxDelay     upper bound of the retry delay
     * @param batchSize    pending cancellations claimed per poll
     */
    public record CancellationRetry(@DefaultValue("1s") Duration pollInterval,
                                    @DefaultValue("1s") Duration initialDelay,
                                    @DefaultValue("10s") Duration maxDelay,
                                    @DefaultValue("20") int batchSize) {
    }
}
