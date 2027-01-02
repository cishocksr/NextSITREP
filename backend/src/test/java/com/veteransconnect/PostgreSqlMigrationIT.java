package com.veteransconnect;

import com.veteransconnect.config.DatabaseMigration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs in a separate JVM before PostgreSqlIT. Only this phase receives migration credentials. */
class PostgreSqlMigrationIT {
    private static final String ROLE = "nextsitrep_migrator";
    private final String password = System.getenv("T15_MIGRATION_PASSWORD");

    private JdbcTemplate emptyDatabase(String name) throws SQLException {
        assertThat(System.getenv().containsKey("SPRING_DATASOURCE_PASSWORD")).isFalse();
        var source = new DriverManagerDataSource(PostgreSqlIT.url(name), ROLE, password);
        try (var connection = source.getConnection()) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
            assertThat(connection.getMetaData().getDatabaseMajorVersion()).isEqualTo(15);
            assertThat(connection.getCatalog()).isEqualTo(name);
            System.out.println("T15 PostgreSQL " + connection.getMetaData().getDatabaseProductVersion());
        }
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("select count(*) from pg_tables where schemaname='public'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("""
                select current_user = 'nextsitrep_migrator' and not rolsuper and not rolcreatedb
                    and not rolcreaterole and not rolreplication and not rolbypassrls
                    and not exists (select from pg_auth_members where member=r.oid)
                from pg_roles r where rolname=current_user
                """, Boolean.class)).isTrue();
        return jdbc;
    }

    @Test
    void cleanMigrationAndRepeat() throws SQLException {
        var jdbc = emptyDatabase("t11");
        DatabaseMigration.migrate(PostgreSqlIT.url("t11"), password);
        DatabaseMigration.migrate(PostgreSqlIT.url("t11"), password);
        assertThat(jdbc.queryForList("select installed_by from flyway_schema_history order by installed_rank",
                String.class)).containsExactly(ROLE, ROLE, ROLE);
    }

    @Test
    void upgradeFromV1PreservesLegacyDataAndEnforcesV2() throws SQLException {
        var jdbc = emptyDatabase("t11_upgrade");
        var source = jdbc.getDataSource();
        Flyway.configure().dataSource(source).target("1").load().migrate();
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into users (id,email,first_name,last_name,branch_of_service,zip_code,
                                   password_hash,created_at,updated_at)
                values (?,?,'Fixture','Tester','MARINES','12345','synthetic',now(),now())
                """, id, " Legacy@Example.Test ");
        DatabaseMigration.migrate(PostgreSqlIT.url("t11_upgrade"), password);
        assertThat(jdbc.queryForObject("select branch_of_service from users where id=?", String.class, id))
                .isEqualTo("MARINE_CORPS");
        assertThat(jdbc.queryForObject("select email from users where id=?", String.class, id))
                .isEqualTo("legacy@example.test");
        PostgreSqlIT.assertState("23514", () -> jdbc.update("update users set email='LEGACY@example.test' where id=?", id));
        PostgreSqlIT.assertState("23514", () -> jdbc.update("update users set branch_of_service='MARINES' where id=?", id));
    }

    @Test
    void collisionBlocksUpgradeWithoutReassigningAccounts() throws SQLException {
        var jdbc = emptyDatabase("t31_collision");
        Flyway.configure().dataSource(jdbc.getDataSource()).target("2").load().migrate();
        for (String email : java.util.List.of("Test@example.test", " test@example.test ")) {
            jdbc.update("""
                    insert into users (id,email,first_name,last_name,branch_of_service,zip_code,
                                       password_hash,created_at,updated_at)
                    values (?,?,'Fixture','Tester','ARMY','12345','synthetic',now(),now())
                    """, UUID.randomUUID(), email);
        }
        var before = jdbc.queryForList("select id,email from users order by id");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> DatabaseMigration.migrate(PostgreSqlIT.url("t31_collision"), password))
                .hasStackTraceContaining("Owner review required").hasStackTraceContaining("Email collision");
        assertThat(jdbc.queryForList("select id,email from users order by id")).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history where version='3'", Integer.class))
                .isZero();
    }

    @Test
    void preparePendingAndInvalidDatabasesForRuntimeRejection() throws SQLException {
        var pending = emptyDatabase("t15_pending");
        Flyway.configure().dataSource(pending.getDataSource()).target("1").load().migrate();
        pending.execute("grant select on public.flyway_schema_history to nextsitrep_runtime");

        var invalid = emptyDatabase("t15_invalid");
        DatabaseMigration.migrate(PostgreSqlIT.url("t15_invalid"), password);
        assertThat(invalid.update("update flyway_schema_history set checksum=0 where version='2'")).isOne();
    }
}
