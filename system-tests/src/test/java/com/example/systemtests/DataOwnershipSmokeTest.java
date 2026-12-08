package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Tag;

/** Each service role may connect only to its own database; enforced by PostgreSQL privileges. */
@Tag("smoke")
class DataOwnershipSmokeTest {

    @ParameterizedTest(name = "{0} -> {1} database: allowed={2}")
    @CsvSource({
            "orders_svc,        orders,        true",
            "orders_svc,        inventory,     false",
            "orders_svc,        notifications, false",
            "inventory_svc,     inventory,     true",
            "inventory_svc,     orders,        false",
            "inventory_svc,     notifications, false",
            "notifications_svc, notifications, true",
            "notifications_svc, orders,        false",
            "notifications_svc, inventory,     false",
    })
    @DisplayName("database CONNECT privileges follow service ownership")
    void connectPrivileges(String role, String database, boolean allowed) {
        Compose.Result r = Compose.run(60, "exec", "-T", "postgres",
                "psql", "-U", role, "-d", database, "-tAc", "SELECT current_user");
        if (allowed) {
            assertThat(r.exitCode()).as("%s connecting to %s should succeed; output: %s", role, database, r.output())
                    .isZero();
            assertThat(r.output().trim()).isEqualTo(role);
        } else {
            assertThat(r.exitCode()).as("%s connecting to %s must be refused; output: %s", role, database, r.output())
                    .isNotZero();
            assertThat(r.output()).as("refusal reason").contains("permission denied for database");
        }
    }
}
