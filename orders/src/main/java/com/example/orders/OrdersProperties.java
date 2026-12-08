package com.example.orders;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param inventoryBaseUrl base URL of the Inventory service HTTP API
 * @param inventoryTimeout connect and read timeout for calls to Inventory
 * @param eventsExchange   RabbitMQ exchange that order events are published to
 */
@ConfigurationProperties(prefix = "orders")
public record OrdersProperties(String inventoryBaseUrl, Duration inventoryTimeout, String eventsExchange) {
}
