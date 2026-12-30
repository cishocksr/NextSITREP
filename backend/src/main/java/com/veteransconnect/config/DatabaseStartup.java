package com.veteransconnect.config;

import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

@Configuration(proxyBeanMethods = false)
class DatabaseStartup {
    @Bean
    FlywayMigrationStrategy validateBeforeServing(DataSource dataSource, Environment environment) {
        return flyway -> {
            var jdbc = new JdbcTemplate(dataSource);
            String product = jdbc.execute((ConnectionCallback<String>)
                    connection -> connection.getMetaData().getDatabaseProductName());
            if (environment.matchesProfiles("deploy") && !Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()", Boolean.class))) {
                throw new IllegalStateException("Encrypted PostgreSQL session required");
            }
            if ("H2".equals(product)) {
                flyway.migrate(); // Existing in-memory test fixtures start empty.
                return;
            }
            if (!"PostgreSQL".equals(product) || !Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT current_user = 'nextsitrep_runtime' AND session_user = current_user
                        AND NOT (rolsuper OR rolinherit OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls)
                        AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member = r.oid)
                        AND NOT has_database_privilege(current_database(), 'CREATE,TEMPORARY')
                        AND NOT has_schema_privilege('public', 'CREATE')
                        AND NOT has_any_column_privilege('public.flyway_schema_history', 'INSERT,UPDATE,REFERENCES')
                        AND NOT has_table_privilege('public.flyway_schema_history',
                            'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
                    FROM pg_roles r WHERE rolname = current_user
                    """, Boolean.class))) {
                throw new IllegalStateException("Restricted PostgreSQL runtime role required");
            }
            if (flyway.info().pending().length != 0) {
                throw new IllegalStateException("Pending database migrations require the migration job");
            }
            flyway.validate();
        };
    }
}
