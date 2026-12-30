package com.veteransconnect;

import com.veteransconnect.dto.SavedResourceResponse;
import com.veteransconnect.service.SavedResourceService;
import org.assertj.core.api.ThrowableAssert;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static com.veteransconnect.support.SavedResourceFixtures.request;
import static org.assertj.core.api.Assertions.*;

/** Run via scripts/ci/test-postgresql.sh. Each invocation owns two empty PostgreSQL databases. */
class PostgreSqlIT {
    private static final String SAVED = "/api/v1/resources/saved";
    private static final String ALICE = "alice@example.test";
    private static final String BOB = "bob@example.test";

    private static String url(String database) {
        int port = Integer.parseInt(System.getenv("T11_PORT"));
        return "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
    }

    private static JdbcTemplate emptyDatabase(String name) throws SQLException {
        var source = new DriverManagerDataSource(url(name), "t11", System.getenv("SPRING_DATASOURCE_PASSWORD"));
        try (var connection = source.getConnection()) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
            assertThat(connection.getMetaData().getDatabaseMajorVersion()).isEqualTo(15);
            assertThat(connection.getCatalog()).isEqualTo(name);
            System.out.println("T11 PostgreSQL " + connection.getMetaData().getDatabaseProductVersion());
        }
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("select count(*) from pg_tables where schemaname='public'", Integer.class))
                .isZero();
        return jdbc;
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
                """, id, ALICE);
        var flyway = Flyway.configure().dataSource(source).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
        flyway.validate();
        assertThat(jdbc.queryForObject("select branch_of_service from users where id=?", String.class, id))
                .isEqualTo("MARINE_CORPS");
        assertState("23514", () -> jdbc.update("update users set branch_of_service='MARINES' where id=?", id));
    }

    private static ConfigurableApplicationContext start() {
        return SpringApplication.run(VeteransConnectApplication.class,
                "--spring.profiles.active=test", "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=" + url("t11"), "--spring.datasource.username=t11",
                "--spring.datasource.driver-class-name=org.postgresql.Driver",
                "--spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect");
    }

    private static void verifyApplicationDatabase(ConfigurableApplicationContext app) {
        var jdbc = app.getBean(JdbcTemplate.class);
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("t11");
        assertThat(jdbc.queryForObject("show server_version_num", Integer.class) / 10000).isEqualTo(15);
        var flyway = app.getBean(Flyway.class);
        flyway.validate();
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(jdbc.queryForList("select version from flyway_schema_history where success order by installed_rank",
                String.class)).containsExactly("1", "2");
    }

    @Test
    void migrateAuthenticatePersistRestartAndDelete() throws Exception {
        var jdbc = emptyDatabase("t11");
        SavedResourceResponse updated;
        try (var app = start()) {
            verifyApplicationDatabase(app);
            try (var alice = new Session(app); var bob = new Session(app)) {
                alice.register(ALICE);
                bob.register(BOB);
                var input = request("fixture", "synthetic");
                var saved = alice.write("POST", SAVED, input, 201);
                assertThat(saved.notes()).isEqualTo(input.notes());
                assertThat(saved.savedAt()).isNotNull();
                assertThat(saved.updatedAt()).isNotNull();
                assertCommittedTimes(jdbc, saved);
                assertThat(alice.list()).containsExactly(saved);
                alice.write("POST", SAVED, input, 409);
                String path = SAVED + "/" + saved.id();
                assertThat(bob.list()).isEmpty();
                bob.write("PATCH", path + "/notes", Map.of("notes", "denied"), 404);
                bob.write("DELETE", path, null, 404);
                assertThat(alice.list()).containsExactly(saved);
                updated = alice.write("PATCH", path + "/notes", Map.of("notes", "synthetic edit"), 200);
                assertThat(updated.notes()).isEqualTo("synthetic edit");
                assertThat(updated.savedAt()).isEqualTo(saved.savedAt());
                assertThat(updated.updatedAt()).isAfter(saved.updatedAt());
                assertCommittedTimes(jdbc, updated);
                assertThat(alice.list()).containsExactly(updated);
                verifyRollbackAndConstraints(app, updated);
                assertThat(alice.list()).containsExactly(updated);
                bob.write("POST", SAVED, input, 201);
            }
        }
        assertThat(jdbc.queryForObject("select count(*) from saved_resources", Integer.class)).isEqualTo(2);
        try (var restarted = start(); var alice = new Session(restarted); var bob = new Session(restarted)) {
            verifyApplicationDatabase(restarted);
            alice.login(ALICE);
            bob.login(BOB);
            assertThat(alice.list()).containsExactly(updated);
            alice.write("DELETE", SAVED + "/" + updated.id(), null, 204);
            assertThat(alice.list()).isEmpty();
            assertThat(bob.list()).hasSize(1);
            assertThat(bob.list()[0].notes()).isEqualTo("Original notes");
        }
        assertThat(jdbc.queryForObject("select count(*) from saved_resources where id=?", Integer.class, updated.id()))
                .isZero();
    }

    private static void assertCommittedTimes(JdbcTemplate independent, SavedResourceResponse row) {
        record Times(LocalDateTime saved, LocalDateTime updated) {}
        var committed = independent.queryForObject("select saved_at, updated_at from saved_resources where id=?",
                (rs, index) -> new Times(rs.getObject("saved_at", LocalDateTime.class),
                        rs.getObject("updated_at", LocalDateTime.class)), row.id());
        assertThat(committed).isEqualTo(new Times(row.savedAt(), row.updatedAt()));
    }

    private static void verifyRollbackAndConstraints(ConfigurableApplicationContext app, SavedResourceResponse row) {
        var jdbc = app.getBean(JdbcTemplate.class);
        var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        var service = app.getBean(SavedResourceService.class);
        assertState("23505", () -> tx.executeWithoutResult(status -> {
            service.updateNotes(ALICE, row.id(), "must roll back");
            assertThat(jdbc.queryForObject("select notes from saved_resources where id=?", String.class, row.id()))
                    .isEqualTo("must roll back");
            jdbc.update("""
                    insert into saved_resources (id,user_id,external_id,source_api,resource_name,category,saved_at,updated_at)
                    select ?,user_id,external_id,source_api,resource_name,category,saved_at,updated_at
                    from saved_resources where id=?
                    """, UUID.randomUUID(), row.id());
        }));
        assertState("23503", () -> jdbc.update("update saved_resources set user_id=? where id=?",
                UUID.randomUUID(), row.id()));
    }

    private static void assertState(String state, ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation).isInstanceOf(DataIntegrityViolationException.class)
                .rootCause().isInstanceOfSatisfying(SQLException.class, error ->
                        assertThat(error.getSQLState()).isEqualTo(state));
    }

    /** Real loopback HTTP, separate cookie stores and the application's CSRF bootstrap. */
    private static final class Session implements AutoCloseable {
        private final CookieManager cookies = new CookieManager();
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();
        private final ObjectMapper json;
        private final String origin;
        private static final String PASSWORD = "T11-synthetic-passphrase";

        Session(ConfigurableApplicationContext app) {
            json = app.getBean(ObjectMapper.class);
            origin = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
        }

        void register(String email) throws Exception {
            send("POST", "/api/v1/auth/register", Map.of("email", email, "password", PASSWORD,
                    "firstName", "Synthetic", "lastName", "Tester", "branchOfService", "ARMY", "zipCode", "12345"), 201);
        }

        void login(String email) throws Exception {
            send("POST", "/api/v1/auth/login", Map.of("email", email, "password", PASSWORD), 200);
        }

        SavedResourceResponse[] list() throws Exception {
            return json.readValue(send("GET", SAVED, null, 200), SavedResourceResponse[].class);
        }

        SavedResourceResponse write(String method, String path, Object body, int expected) throws Exception {
            String response = send(method, path, body, expected);
            return expected == 200 || expected == 201 ? json.readValue(response, SavedResourceResponse.class) : null;
        }

        private String send(String method, String path, Object body, int status) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(10));
            if (!method.equals("GET")) {
                send("GET", "/api/v1/auth/csrf", null, 204);
                var csrf = cookies.getCookieStore().getCookies().stream()
                        .filter(cookie -> cookie.getName().equals("XSRF-TOKEN")).findFirst().orElseThrow();
                request.header("X-XSRF-TOKEN", csrf.getValue());
            }
            request.header("Content-Type", "application/json").method(method, body == null
                    ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("%s %s", method, path).isEqualTo(status);
            return response.body();
        }

        @Override
        public void close() {
            http.close();
        }
    }
}
