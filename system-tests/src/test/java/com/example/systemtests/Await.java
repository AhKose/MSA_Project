package com.example.systemtests;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/** Bounded polling for asynchronous effects. Fails with a descriptive AssertionError on timeout. */
final class Await {

    private Await() {
    }

    /** Polls until the supplier returns non-null, or fails after {@link Env#ASYNC_TIMEOUT}. */
    static <T> T until(String description, Supplier<T> probe) {
        return until(description, Env.ASYNC_TIMEOUT, probe);
    }

    static <T> T until(String description, Duration timeout, Supplier<T> probe) {
        Instant deadline = Instant.now().plus(timeout);
        int attempts = 0;
        Throwable lastError = null;
        while (true) {
            attempts++;
            try {
                T value = probe.get();
                if (value != null) {
                    return value;
                }
            } catch (AssertionError | RuntimeException e) {
                lastError = e;
            }
            if (Instant.now().isAfter(deadline)) {
                AssertionError failure = new AssertionError("Timed out after " + timeout.toSeconds() + "s ("
                        + attempts + " attempts) waiting for: " + description
                        + (lastError != null ? "; last error: " + lastError.getMessage() : ""));
                if (lastError != null) {
                    failure.initCause(lastError);
                }
                throw failure;
            }
            sleep(Env.POLL_INTERVAL);
        }
    }

    static void sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
