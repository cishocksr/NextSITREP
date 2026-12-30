package com.veteransconnect.config;

import org.flywaydb.core.Flyway;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

/** One-shot pre-deploy entry point. Never starts Spring or the HTTP server. */
public final class DatabaseMigration {
    private DatabaseMigration() {}

    public static void main(String[] args) throws Exception {
        String url = System.getenv("SPRING_DATASOURCE_URL");
        if (url == null || !StartupConfigurationValidator.verifiedPostgresUrl(url)) {
            throw new IllegalArgumentException("Expected a verify-full PostgreSQL URL with root CA");
        }
        String password = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Migration password required on stdin");
        }
        migrate(url, password);
    }

    public static void migrate(String url, String password) throws SQLException {
        var flyway = Flyway.configure().dataSource(url, "nextsitrep_migrator", password)
                .cleanDisabled(true).load();
        flyway.migrate();
        flyway.validate();

        // Grant only named objects after successful migration. Never grant future tables by default.
        try (var connection = flyway.getConfiguration().getDataSource().getConnection();
             var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("GRANT SELECT ON public.flyway_schema_history TO nextsitrep_runtime");
            statement.execute("GRANT SELECT, INSERT ON public.users TO nextsitrep_runtime");
            statement.execute("""
                    GRANT SELECT, INSERT, DELETE, UPDATE (notes, updated_at)
                    ON public.saved_resources TO nextsitrep_runtime
                    """);
            connection.commit();
        }
    }
}
