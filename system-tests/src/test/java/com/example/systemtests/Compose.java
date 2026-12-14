package com.example.systemtests;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Runs documented docker compose commands against the stack under test. */
final class Compose {

    record Result(int exitCode, String output) {
    }

    private Compose() {
    }

    /** The documented demo-data command: resets demo products to known stock quantities. */
    static void loadDemoData() {
        Result r = run(180, "run", "--rm", "demo-data");
        if (r.exitCode() != 0) {
            throw new AssertionError("'docker compose run --rm demo-data' failed (exit " + r.exitCode() + "):\n"
                    + r.output());
        }
    }

    /** Restarts the three application services (volumes are kept) and waits until they are healthy again. */
    static void restartApplicationServices() {
        Result restart = run(300, "restart", "orders", "inventory", "notifications");
        if (restart.exitCode() != 0) {
            throw new AssertionError("'docker compose restart' failed:\n" + restart.output());
        }
        Result wait = run(300, "up", "-d", "--wait", "orders", "inventory", "notifications", "web");
        if (wait.exitCode() != 0) {
            throw new AssertionError("Services did not become healthy after restart:\n" + wait.output());
        }
    }

    static void stop(String service) {
        Result r = run(120, "stop", service);
        if (r.exitCode() != 0) {
            throw new AssertionError("'docker compose stop " + service + "' failed:\n" + r.output());
        }
    }

    static void startAndWait(String service) {
        Result r = run(300, "up", "-d", "--wait", service);
        if (r.exitCode() != 0) {
            throw new AssertionError("'docker compose up -d --wait " + service + "' failed:\n" + r.output());
        }
    }

    /** Starts one service without starting or recreating its dependencies, and waits until it is healthy. */
    static void startAndWaitNoDeps(String service) {
        Result r = run(300, "up", "-d", "--no-deps", "--wait", service);
        if (r.exitCode() != 0) {
            throw new AssertionError("'docker compose up -d --no-deps --wait " + service + "' failed:\n" + r.output());
        }
    }

    /** Restarts one service's process (container and data kept), without touching its dependencies. */
    static void restartNoDeps(String service) {
        Result r = run(300, "restart", "--no-deps", service);
        if (r.exitCode() != 0) {
            throw new AssertionError("'docker compose restart --no-deps " + service + "' failed:\n" + r.output());
        }
        startAndWaitNoDeps(service);
    }

    static final String ORDERS_INVENTORY_BASE_URL = "ORDERS_INVENTORY_BASE_URL";

    /**
     * (Re)creates the Orders container with the given Inventory base URL, or the default {@code http://inventory:8080}
     * when {@code inventoryBaseUrl} is null. Recreating it also restarts the Orders process. A no-op when unchanged.
     */
    static void pointOrdersAtInventory(String inventoryBaseUrl) {
        Map<String, String> env = new HashMap<>();
        env.put(ORDERS_INVENTORY_BASE_URL, inventoryBaseUrl); // null removes it
        Result r = run(env, 300, "up", "-d", "--no-deps", "--wait", "orders");
        if (r.exitCode() != 0) {
            throw new AssertionError("Recreating orders with Inventory at " + inventoryBaseUrl + " failed:\n" + r.output());
        }
    }

    /** Starts the "inventory-faults" proxy (compose profile "faults"): release answers are lost on the way back. */
    static void startFaultProxy() {
        startAndWaitNoDeps("inventory-faults");
    }

    static void removeFaultProxy() {
        run(120, "rm", "--stop", "--force", "inventory-faults");
    }

    /** Runs one SQL query inside the postgres container as the given service role; returns trimmed output rows. */
    static String sql(String role, String database, String query) {
        Result r = run(60, "exec", "-T", "postgres", "psql", "-U", role, "-d", database, "-tA", "-F", "|", "-c", query);
        if (r.exitCode() != 0) {
            throw new AssertionError("psql as " + role + " on " + database + " failed:\n" + r.output());
        }
        return r.output().trim();
    }

    static Result run(long timeoutSeconds, String... args) {
        return run(Map.of(), timeoutSeconds, args);
    }

    /** @param env environment changes for the docker compose process; a null value removes the variable */
    static Result run(Map<String, String> env, long timeoutSeconds, String... args) {
        List<String> command = new ArrayList<>(List.of("docker", "compose"));
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(Env.COMPOSE_DIR.toFile()).redirectErrorStream(true);
        env.forEach((k, v) -> {
            if (v == null) {
                pb.environment().remove(k);
            } else {
                pb.environment().put(k, v);
            }
        });
        try {
            Process p = pb.start();
            p.getOutputStream().close();
            StringBuilder out = new StringBuilder();
            Thread reader = Thread.ofVirtual().start(() -> {
                try {
                    out.append(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // process ended
                }
            });
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new AssertionError(String.join(" ", command) + " timed out after " + timeoutSeconds + "s");
            }
            reader.join(5_000);
            return new Result(p.exitValue(), out.toString());
        } catch (IOException e) {
            throw new AssertionError("Could not run " + String.join(" ", command) + " in " + Env.COMPOSE_DIR
                    + " (is the Docker CLI on PATH?): " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted", e);
        }
    }
}
