# NS-011 / T11 — PostgreSQL integration and migration verification

**December 29, 2026 · Local verification passed · Awaiting PR review**

Branch `test/t11-postgresql-integration` starts at `4d6e85d`. This is evidence for
[R11, R13 and R29](../AUDIT_RECONCILIATION.md) and the [T11 acceptance criteria](../REMEDIATION_ROADMAP.md#L31).

## Reproduce

Use Bash, OpenSSL, Docker Engine with a local daemon, and a Java 21 JDK selected
through `JAVA_HOME` and `PATH`. The Maven Wrapper and Docker may need network access
to obtain pinned inputs. From the repository root run the following commands.

```bash
java -version
bash scripts/ci/test-postgresql.sh
(cd backend && ./mvnw clean verify -B -ntp)
```

The [runner](../../scripts/ci/test-postgresql.sh) starts an automatically removed
container using the PostgreSQL 15 Alpine multi-platform image pinned at
`sha256:3d0f7584ed7d04e27fa050d6683a74746608faf21f202be78460d679cc56461f`.
This matches the major version defined in [Development Compose](../../docker-compose.aws-dev.yml#L5).
The test does not inspect a deployed database. It uses a 256 MiB tmpfs data
directory, a random loopback port, a per-run password, and two synthetic databases.
No project Compose stack, existing database, host data mount or persistent volume
is required. The exit trap stops only the container created for this run.

The runner explicitly selects `PostgreSqlIT` with Maven Surefire. This separate
CI step runs before the standard backend verification in [ci.yml](../../.github/workflows/ci.yml#L88).
Inspect the focused Surefire results in `backend/target/surefire-reports/` before
the next clean build. Both commands start clean. The second produces the ordinary
JaCoCo report and retains the existing 70% line gate. The fast H2 tests remain active.

## Observed evidence

Docker Engine 29.10.1 on local ARM64, PostgreSQL 15.18, Temurin 21.0.13.1,
Spring Boot 4.1.4 and JaCoCo 0.8.14. All requests used synthetic accounts and
resources. No live providers were queried.

| Check | Result |
| --- | --- |
| [Database identity](../../backend/src/test/java/com/veteransconnect/PostgreSqlIT.java#L42) | Both databases began with no public tables. JDBC reported PostgreSQL major 15. Application SQL checked the database name and server version. The test overrides the test profile's H2 driver, URL and dialect. |
| [Clean startup and restart](../../backend/src/test/java/com/veteransconnect/PostgreSqlIT.java#L75) | Spring started embedded Tomcat twice on random loopback ports. Flyway applied V1 and V2 on first startup. Both contexts validated both migrations with no pending work. The second startup reported the schema up to date. Hibernate schema validation and Flyway clean protection stayed enabled. |
| [V1 upgrade](../../backend/src/test/java/com/veteransconnect/PostgreSqlIT.java#L57) | In a second database, Flyway stopped at V1. V2 converted a synthetic MARINES row to MARINE_CORPS under the same UUID. The new CHECK rejected MARINES with SQLSTATE 23514. |
| [Registration and ownership](../../backend/src/test/java/com/veteransconnect/PostgreSqlIT.java#L95) | Two HTTP clients registered with separate cookies and CSRF bootstrap. Duplicate save returned 409. The second account saw an empty list and received 404 for foreign edit/delete. Both could save the same provider tuple independently. |
| Persistence and deletion | Both rows remained after closing the first application context. A fresh Spring context and new clients logged in again. The owner read the edited record, deleted it with 204 and saw an empty list. The other account retained its original notes. A direct query confirmed deletion. |
| [Timestamps](../../backend/src/test/java/com/veteransconnect/PostgreSqlIT.java#L142) | Both create and update responses matched independent committed PostgreSQL reads exactly. savedAt stayed fixed and updatedAt advanced. The prior T10 null/stale symptoms did not reproduce. |
| [Database failure and rollback](../../backend/src/test/java/com/veteransconnect/PostgreSqlIT.java#L150) | Inside a Spring transaction, SQL observed the flushed notes edit before a duplicate tuple caused 23505. A subsequent API read matched the entire pre-transaction record. An invalid owner update failed with FK violation 23503. |

| Final local command | Exit | Tests | Failures / errors / skipped |
| --- | ---: | ---: | ---: |
| `bash scripts/ci/test-postgresql.sh` | 0 | 2 | 0 / 0 / 0 |
| `./mvnw clean verify -B -ntp` in backend | 0 | 297 | 0 / 0 / 0 |

Full-suite JaCoCo recorded 3,902/4,170 instructions (93.57%), 346/431 branches
(80.28%) and 831/891 lines (93.27%). Maven and the XML testcase elements both
count 297. The suite-level XML counts for two controller suites each undercount
by one. The PostgreSQL executions are separate from those figures.

An initial focused compilation failed on a missing test import, corrected before
execution. A subsequent focused run passed but reported stale JaCoCo data. Adding
`clean` removed that warning in the final run. Hibernate noted the explicit
PostgreSQL dialect override. Spring reported its existing authentication-provider
and open-in-view warnings. The ordinary suite also reported that the H2 version
exceeds Flyway's tested range. No gates or dependency versions changed.

## Scope remaining

- R11 still requires migration/runtime role separation, TLS identity, durable
  backups, an isolated restore and deployment rollback evidence. This test uses
  a disposable database owner. The database process stayed up across the Spring
  restart. No process crash, storage loss or restore was simulated.
- R13 gains real PostgreSQL and authenticated HTTP coverage. Hosted CI, deployed
  HTTPS ingress and browser acceptance remain separate.
- R29 establishes local timestamp equality for these writes. The schema still
  uses offset-free timestamps. Cross-timezone policy, legacy interpretation
  and any subsequent T39 change require separate review.
- No production SQL, application logic or schema changed. No data migration or
  rollback is needed to remove this test-only change.
