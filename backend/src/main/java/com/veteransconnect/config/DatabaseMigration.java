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
            // Table-only backups do not include routines. Restore this restricted operation on every grant pass.
            statement.execute("""
                    CREATE OR REPLACE FUNCTION public.revoke_sessions(varchar,bigint)
                    RETURNS boolean LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog AS $$
                      UPDATE public.users SET session_version=session_version+1
                      WHERE email=$1 AND session_version=$2 RETURNING true
                    $$
                    """);
            statement.execute("REVOKE ALL ON FUNCTION public.revoke_sessions(varchar,bigint) FROM PUBLIC");
            statement.execute("GRANT EXECUTE ON FUNCTION public.revoke_sessions(varchar,bigint) TO nextsitrep_runtime");
            statement.execute("""
                    CREATE OR REPLACE FUNCTION public.reset_verified_password(uuid, bigint, varchar)
                    RETURNS boolean LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog AS $$
                      UPDATE public.users SET password_hash=$3, session_version=session_version+1,
                          updated_at=CURRENT_TIMESTAMP
                      WHERE id=$1 AND session_version=$2 AND email_verified AND NOT disabled
                      RETURNING true
                    $$
                    """);
            statement.execute("REVOKE ALL ON FUNCTION public.reset_verified_password(uuid,bigint,varchar) FROM PUBLIC");
            statement.execute("GRANT EXECUTE ON FUNCTION public.reset_verified_password(uuid,bigint,varchar) TO nextsitrep_runtime");
            // Operator-only. The caller must already have UPDATE rights and a current version.
            statement.execute("""
                    CREATE OR REPLACE FUNCTION public.set_account_disabled(uuid, bigint, boolean)
                    RETURNS bigint LANGUAGE sql SECURITY INVOKER SET search_path = pg_catalog AS $$
                      UPDATE public.users SET disabled=$3, session_version=session_version+1,
                          updated_at=CURRENT_TIMESTAMP
                      WHERE id=$1 AND session_version=$2 AND disabled<>$3
                      RETURNING session_version
                    $$
                    """);
            statement.execute("""
                    REVOKE ALL ON FUNCTION public.set_account_disabled(uuid,bigint,boolean)
                    FROM PUBLIC, nextsitrep_runtime
                    """);
            connection.commit();
        }
    }
}
