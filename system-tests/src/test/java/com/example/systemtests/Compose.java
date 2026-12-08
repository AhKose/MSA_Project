package com.example.systemtests;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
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

    /** Runs one SQL query inside the postgres container as the given service role; returns trimmed output rows. */
    static String sql(String role, String database, String query) {
        Result r = run(60, "exec", "-T", "postgres", "psql", "-U", role, "-d", database, "-tA", "-F", "|", "-c", query);
        if (r.exitCode() != 0) {
            throw new AssertionError("psql as " + role + " on " + database + " failed:\n" + r.output());
        }
        return r.output().trim();
    }

    static Result run(long timeoutSeconds, String... args) {
        List<String> command = new ArrayList<>(List.of("docker", "compose"));
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(Env.COMPOSE_DIR.toFile()).redirectErrorStream(true);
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
