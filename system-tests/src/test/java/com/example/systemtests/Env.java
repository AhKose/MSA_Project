package com.example.systemtests;

import java.nio.file.Path;
import java.time.Duration;

/** Test settings, overridable with -D system properties. */
final class Env {

    static final String BASE_URL = prop("ui.baseUrl", "http://localhost:8080").replaceAll("/+$", "");
    static final String RABBIT_HOST = prop("rabbitmq.host", "localhost");
    static final int RABBIT_PORT = Integer.parseInt(prop("rabbitmq.port", "5672"));
    static final String RABBIT_VHOST = prop("rabbitmq.vhost", "msa");
    static final String RABBIT_USER = prop("rabbitmq.user", "smoke_observer");
    static final String RABBIT_PASSWORD = prop("rabbitmq.password", "smoke_observer_pw");
    /** Broker administrator (local dev default), only to publish synthetic events in RollingCompatibilitySmokeTest. */
    static final String RABBIT_ADMIN_USER = prop("rabbitmq.adminUser", "admin");
    static final String RABBIT_ADMIN_PASSWORD = prop("rabbitmq.adminPassword", "admin_dev_pw");
    /** Host port of the Toxiproxy API of the optional inventory-proxy service (compose profile "faults"). */
    static final int TOXIPROXY_API_PORT = Integer.parseInt(prop("toxiproxy.port", "8474"));
    static final Path COMPOSE_DIR = Path.of(prop("compose.dir", "..")).toAbsolutePath().normalize();
    static final Path CONTRACTS_DIR = Path.of(prop("contracts.dir", "../contracts")).toAbsolutePath().normalize();
    static final Path ARTIFACTS_DIR = Path.of(prop("artifacts.dir", "target/test-artifacts")).toAbsolutePath();

    /** Upper bound for asynchronous effects (event delivery, notification creation). */
    static final Duration ASYNC_TIMEOUT = Duration.ofSeconds(Long.parseLong(prop("async.timeoutSeconds", "30")));
    static final Duration POLL_INTERVAL = Duration.ofMillis(250);

    private Env() {
    }

    private static String prop(String key, String def) {
        String v = System.getProperty(key);
        return v == null || v.isBlank() ? def : v;
    }
}
