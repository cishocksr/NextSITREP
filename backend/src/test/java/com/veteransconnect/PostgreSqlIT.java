package com.veteransconnect;

import com.veteransconnect.dto.SavedResourceResponse;
import com.veteransconnect.service.SavedResourceService;
import org.assertj.core.api.ThrowableAssert;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.exception.FlywayValidateException;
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

/** Run via scripts/ci/test-postgresql.sh. This phase receives only runtime credentials. */
class PostgreSqlIT {
    private static final String REGISTER = "/api/v1/auth/registration-email";
    private static final String RESET = "/api/v1/auth/reset-password";
    private static final String SAVED = "/api/v1/resources/saved";
    private static final String ALICE = "alice@example.test";
    private static final String BOB = "bob@example.test";

    static String url(String database) {
        int port = Integer.parseInt(System.getenv("T11_PORT"));
        return "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
    }

    @Test
    void pendingAndInvalidMigrationsPreventStartup() {
        assertThatThrownBy(() -> start("t15_pending").close())
                .hasStackTraceContaining("Pending database migrations require the migration job");
        assertThatThrownBy(() -> start("t15_invalid").close())
                .hasRootCauseInstanceOf(FlywayValidateException.class)
                .hasStackTraceContaining("checksum mismatch");
    }

    private static ConfigurableApplicationContext start(String database) {
        assertThat(System.getenv().keySet()).doesNotContain("T15_MIGRATION_PASSWORD", "POSTGRES_PASSWORD",
                "SPRING_FLYWAY_USER", "SPRING_FLYWAY_PASSWORD");
        return SpringApplication.run(VeteransConnectApplication.class,
                "--spring.profiles.active=test", "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=" + url(database), "--spring.datasource.username=nextsitrep_runtime",
                "--spring.datasource.driver-class-name=org.postgresql.Driver",
                "--spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect");
    }

    private static JdbcTemplate runtimeDatabase() {
        return new JdbcTemplate(new DriverManagerDataSource(url("t11"), "nextsitrep_runtime",
                System.getenv("SPRING_DATASOURCE_PASSWORD")));
    }

    @Test
    void ownershipAndEffectiveGrantsAreRestricted() {
        var jdbc = runtimeDatabase();
        assertThat(jdbc.queryForObject("""
                select current_user = 'nextsitrep_runtime' and session_user = current_user
                    and not (rolsuper or rolcreatedb or rolcreaterole or rolinherit or rolreplication or rolbypassrls)
                    and not exists (select from pg_auth_members where member=r.oid)
                    and not has_database_privilege(current_database(),'CREATE,TEMPORARY')
                    and not has_schema_privilege('public','CREATE')
                    and not has_table_privilege('users','UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
                    and not has_table_privilege('saved_resources','UPDATE,TRUNCATE,REFERENCES,TRIGGER')
                    and not has_table_privilege('flyway_schema_history','INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
                from pg_roles r where rolname=current_user
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("""
                select pg_get_userbyid(datdba) from pg_database where datname=current_database()
                """, String.class)).isEqualTo("t11_admin");
        assertThat(jdbc.queryForList("select tableowner from pg_tables where schemaname='public'", String.class))
                .containsOnly("nextsitrep_migrator").hasSize(3);
        assertThat(jdbc.queryForList("""
                select column_name from information_schema.columns where table_schema='public'
                    and table_name='saved_resources' and has_column_privilege('saved_resources',column_name,'UPDATE')
                """, String.class)).containsExactlyInAnyOrder("notes", "updated_at");
        assertThat(jdbc.queryForObject("""
                select count(*) from (
                    select datacl as acl from pg_database where datname=current_database()
                    union all select nspacl from pg_namespace where nspname='public'
                    union all select attacl from pg_attribute where attrelid in
                        ('users'::regclass,'saved_resources'::regclass,'flyway_schema_history'::regclass)
                    union all select relacl from pg_class where relnamespace='public'::regnamespace and relkind='r'
                ) objects cross join lateral aclexplode(acl) a where grantee=0 or (is_grantable
                    and grantee='nextsitrep_runtime'::regrole)
                """, Integer.class)).isZero();
    }

    @Test
    void runtimeCannotAdministerOrRewriteSchemaHistoryOrOwnership() {
        var jdbc = runtimeDatabase();
        for (String sql : java.util.List.of(
                "create table public.denied (id int)", "create temporary table denied (id int)",
                "create schema denied", "alter table users add column denied int",
                "create role denied", "create database denied", "set role nextsitrep_migrator",
                "set role t11_admin", "truncate saved_resources",
                "select public.set_account_disabled(gen_random_uuid(),0,true)",
                "update users set session_version=0 where false", "update users set disabled=false where false",
                "update users set email_verified=true where false",
                "update users set password_hash='denied' where false", "delete from users where false",
                "update saved_resources set user_id=null where false",
                "update flyway_schema_history set checksum=0 where false",
                "delete from flyway_schema_history where false",
                "insert into flyway_schema_history default values", "truncate flyway_schema_history")) {
            assertThatThrownBy(() -> jdbc.execute(sql)).as(sql)
                    .rootCause().isInstanceOfSatisfying(SQLException.class, error ->
                            assertThat(error.getSQLState()).isEqualTo("42501"));
        }
    }

    private static void verifyApplicationDatabase(ConfigurableApplicationContext app) {
        var jdbc = app.getBean(JdbcTemplate.class);
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("t11");
        assertThat(jdbc.queryForObject("show server_version_num", Integer.class) / 10000).isEqualTo(15);
        var flyway = app.getBean(Flyway.class);
        flyway.validate();
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(jdbc.queryForList("select version from flyway_schema_history where success order by installed_rank",
                String.class)).containsExactly("1", "2", "3", "4");
    }

    @Test
    void authenticatePersistRestartAndDelete() throws Exception {
        var jdbc = runtimeDatabase();
        SavedResourceResponse updated;
        java.net.HttpCookie copied;
        try (var app = start("t11")) {
            verifyApplicationDatabase(app);
            try (var alice = new Session(app); var bob = new Session(app)) {
                verifyConcurrentWrites(app, jdbc);
                alice.register(" Alice@Example.Test ");
                bob.register(BOB);
                var input = request("fixture", "VA_FACILITIES");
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
                copied = alice.cookies.getCookieStore().getCookies().stream()
                        .filter(c -> c.getName().equals("vc_session")).findFirst().orElseThrow();
                alice.send("POST", "/api/v1/auth/logout", null, 204);
                bob.list();
            }
        }
        assertThat(jdbc.queryForObject("select count(*) from saved_resources", Integer.class)).isEqualTo(2);
        try (var restarted = start("t11"); var alice = new Session(restarted); var bob = new Session(restarted)) {
            verifyApplicationDatabase(restarted);
            alice.cookies.getCookieStore().add(URI.create(alice.origin), copied);
            alice.send("GET", SAVED, null, 401);
            alice.login("ALICE@EXAMPLE.TEST");
            bob.login(BOB);
            assertThat(alice.list()).containsExactly(updated);
            alice.write("DELETE", SAVED + "/" + updated.id(), null, 204);
            assertThat(alice.list()).isEmpty();
            assertThat(bob.list()).hasSize(1);
            assertThat(bob.list()[0].notes()).isEqualTo("Original notes");
            bob.send("POST", "/api/v1/auth/forgot-password", Map.of("email", BOB), 202);
            String proof = bob.mail.take(BOB, com.veteransconnect.security.AccountLinks.Purpose.RESET);
            var reset = Map.of("token", proof, "password", "replacement-synthetic");
            bob.list();
            try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var barrier = new java.util.concurrent.CyclicBarrier(2);
                var a = pool.submit(() -> { barrier.await(); return alice.writeStatus(RESET, reset); });
                var b = pool.submit(() -> { barrier.await(); return bob.writeStatus(RESET, reset); });
                assertThat(java.util.List.of(a.get(), b.get())).containsExactlyInAnyOrder(204, 400);
            }
            bob.send("GET", SAVED, null, 401);
            bob.send("POST", RESET, reset, 400);
            bob.send("POST", "/api/v1/auth/login", Map.of("email", BOB, "password", Session.PASSWORD), 401);
            bob.send("POST", "/api/v1/auth/login", Map.of("email", BOB, "password", "replacement-synthetic"), 200);
            assertThat(bob.list()).hasSize(1);
            assertThat(alice.list()).isEmpty();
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
        assertState("23503", () -> jdbc.update("""
                insert into saved_resources (id,user_id,external_id,source_api,resource_name,category,saved_at,updated_at)
                values (?,?,'orphan','synthetic','Fixture','HEALTHCARE',now(),now())
                """, UUID.randomUUID(), UUID.randomUUID()));
    }

    static void assertState(String state, ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation).isInstanceOf(DataIntegrityViolationException.class)
                .rootCause().isInstanceOfSatisfying(SQLException.class, error ->
                        assertThat(error.getSQLState()).isEqualTo(state));
    }

    private static void verifyConcurrentWrites(ConfigurableApplicationContext app, JdbcTemplate jdbc) throws Exception {
        try (var first = new Session(app); var second = new Session(app);
             var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            String email = "race@example.test";
            String proofA = first.proof(email);
            String proofB = second.proof(email);
            var start = new java.util.concurrent.CyclicBarrier(2);
            var a = pool.submit(() -> { start.await(); return first.registrationStatus(email, proofA); });
            var b = pool.submit(() -> { start.await(); return second.registrationStatus(" RACE@example.test ", proofB); });
            assertThat(java.util.List.of(a.get(), b.get())).containsExactlyInAnyOrder(201, 409);
            assertThat(jdbc.queryForObject("select count(*) from users where email=?", Integer.class, email)).isOne();
            first.login(email);
            second.login(email);
            var body = request("parallel", "VA_FACILITIES");
            var c = pool.submit(() -> { start.await(); return first.writeStatus(SAVED, body); });
            var d = pool.submit(() -> { start.await(); return second.writeStatus(SAVED, body); });
            assertThat(java.util.List.of(c.get(), d.get())).containsExactlyInAnyOrder(201, 409);
            assertThat(first.list()).hasSize(1);
            first.write("DELETE", SAVED + "/" + first.list()[0].id(), null, 204);
        }
    }

    /** Real loopback HTTP, separate cookie stores and the application's CSRF bootstrap. */
    private static final class Session implements AutoCloseable {
        private final CookieManager cookies = new CookieManager();
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();
        private final ObjectMapper json;
        private final String origin;
        private static final String PASSWORD = "T11-synthetic-passphrase";

        private final TestMailbox mail;

        Session(ConfigurableApplicationContext app) {
            mail = app.getBean(TestMailbox.class);
            json = app.getBean(ObjectMapper.class);
            origin = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
        }

        String proof(String email) throws Exception {
            send("POST", REGISTER, Map.of("email", email), 202);
            return mail.take(com.veteransconnect.validation.EmailIdentity.canonical(email),
                    com.veteransconnect.security.AccountLinks.Purpose.REGISTER);
        }

        void register(String email) throws Exception {
            send("POST", "/api/v1/auth/register", Map.of("token", proof(email), "email", email, "password", PASSWORD,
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

        int registrationStatus(String email, String token) throws Exception {
            return writeStatus("/api/v1/auth/register", Map.of("token", token, "email", email, "password", PASSWORD,
                    "firstName", "Synthetic", "lastName", "Tester", "branchOfService", "ARMY", "zipCode", "12345"));
        }

        int writeStatus(String path, Object body) throws Exception {
            var response = exchange("POST", path, body);
            if (response.statusCode() == 409) {
                assertThat(response.body()).doesNotContain("@", "parallel", "23505", "uq_", "synthetic");
            }
            return response.statusCode();
        }

        private String send(String method, String path, Object body, int status) throws Exception {
            var response = exchange(method, path, body);
            assertThat(response.statusCode()).as("%s %s", method, path).isEqualTo(status);
            return response.body();
        }

        private HttpResponse<String> exchange(String method, String path, Object body) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(10));
            if (!method.equals("GET")) {
                send("GET", "/api/v1/auth/csrf", null, 204);
                var csrf = cookies.getCookieStore().getCookies().stream()
                        .filter(cookie -> cookie.getName().equals("XSRF-TOKEN")).findFirst().orElseThrow();
                request.header("X-XSRF-TOKEN", csrf.getValue());
            }
            request.header("Content-Type", "application/json").method(method, body == null
                    ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        @Override
        public void close() {
            http.close();
        }
    }
}
