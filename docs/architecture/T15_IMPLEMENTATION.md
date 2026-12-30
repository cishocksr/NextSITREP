# T15 — PostgreSQL role separation (R11)

This extends [T11](T11_IMPLEMENTATION.md) for a dedicated PostgreSQL 15 database.
Previously the backend used the Compose bootstrap login and ran Flyway at startup.
A compromised server could change the schema and its migration records.

| Identity | Scope |
|---|---|
| Administrator | Owns the database, controls the public schema through pg_database_owner, provisions logins and reviews grants. Never used by Spring or Flyway. |
| nextsitrep_migrator | CONNECT, USAGE and CREATE in public. Owns the objects it creates including Flyway history. Runs only as a release job. |
| nextsitrep_runtime | CONNECT and USAGE in public. SELECT on history, SELECT and INSERT on users, SELECT/INSERT/DELETE on saved_resources and UPDATE only on notes and updated_at. |

Both application roles have no memberships, inheritance, administrative flags or
database CREATE/TEMP privileges. PUBLIC loses all database and public schema
grants in this database. No blanket grants on future tables or sequences.
Hibernate dynamic updates keep notes edits within the two granted columns.
The shared runtime identity can read all application rows. Account isolation
still depends on server-side ownership checks.

## Fresh database only

1. Start PostgreSQL alone. Use a dedicated administrative session against the
   **empty** application database. The administrator must own it and have
   authority to create roles and alter the migrator's default privileges.
   Verify the target, TLS and backup plan first. With psql from the repository
   root, run the following interactively. Supply distinct random passwords at
   the hidden prompts using SCRAM. Store each in a separate secret scope.

   ```sql
   \set ON_ERROR_STOP on
   \conninfo
   \i scripts/database/roles.sql
   \password nextsitrep_migrator
   \password nextsitrep_runtime
   \i scripts/database/provision.sql
   ```

   Create roles once per dedicated cluster and provision once per new database.
   Restrict connections to other databases separately at the cluster boundary.
   Never reuse these roles across environments.

2. Before each rollout run the matching verified backend JAR in an isolated
   job with only the [T18 verify-full URL and mounted public CA](T18_IMPLEMENTATION.md),
   using SPRING_DATASOURCE_URL without credentials and a private,
   single-line migration secret on stdin. Use a verified TLS connection in
   deployment. Do not use shell tracing, credential arguments or a shared
   environment file. Example from the repository root with Java 21:

   ```bash
   java -Dloader.main=com.veteransconnect.config.DatabaseMigration \
     -cp backend/target/backend-0.0.1-SNAPSHOT.jar \
     org.springframework.boot.loader.launch.PropertiesLauncher \
     < /run/secrets/nextsitrep_migration_password
   ```

   The job runs Flyway migrate and validate with clean disabled, then grants
   the named permissions in a transaction. Require exit 0. Grants are additive.
   Review existing ACLs, ownership, functions and role memberships before each
   rollout. If a grant fails after migration, stop rollout, investigate and
   rerun the reviewed job. Never repair history automatically.

3. End the job and remove its secret access. Start the backend with the
   runtime login and SPRING_DATASOURCE_PASSWORD only for database access.
   Compose supplies the username. Direct deployed launches must set
   SPRING_DATASOURCE_USERNAME=nextsitrep_runtime. Keep administrator variables,
   migration secrets and separate Flyway connection settings out of Spring.
   PostgreSQL startup checks identity and selected effective privileges, rejects
   pending migrations, validates Flyway history and retains Hibernate validation.
   Startup checks do not replace a full ACL review. H2 test fixtures migrate in process.

## Existing installations and recovery

Changing Compose variables cannot change ownership on a populated volume.
Block deployment until a separate owner-approved transition is rehearsed on
an isolated copy. Inventory grants and dependencies, verify recovery, quiesce
writers, transfer only reviewed application objects and history to the migrator,
remove obsolete grants and bootstrap access from the application, then verify
both identities and the new release. Do not run the fresh setup blindly.
Roll back only to a compatible restricted binary or restore a verified backup
into a separate database under the recovery plan. Never restore admin access
to the backend. Deployment automation, secret isolation and rotation, transport
verification (T18) and restore testing (T19) remain release work.

## Repeatable verification

With Docker, OpenSSL and JAVA_HOME pointing at Java 21, run
`bash scripts/ci/test-postgresql.sh` from the repository root. The existing CI
step uses the pinned image, loopback, tmpfs and synthetic data. Separate Maven
processes receive one password each. The script checks Maven output, Surefire
reports and container logs for exact generated passwords. It removes the test
container on exit. Run `cd backend && ./mvnw clean verify -B -ntp` afterward
for the independent standard suite and coverage gate.

### Local evidence — 2026-12-29

On branch security/t15-postgresql-least-privilege based on 608a952, Java
21.0.13.1 and PostgreSQL 15.18, the script exited 0. Three migration tests
and four runtime tests passed with no failures, errors or skips. This covered
empty and repeat migration, V1 legacy data upgrade, pending and invalid
history rejection, object owners, effective privileges, 16 denials (42501),
authenticated writes, restart, ownership, constraints and rollback. The
generated password checks passed. Both Compose definitions rendered with
synthetic inputs and only the runtime database login in the backend.
The separate clean verify exited 0 with 300 passing, zero failed, errored
or skipped. JaCoCo reported 91.36% instructions, 77.83% branches and 90.74%
lines. The packaged launcher rejected empty stdin. The integration suite
called the migration method directly. No deployed job or database was tested.

### Packaged release rehearsal — 2026-12-29

The existing Java 21 JAR based on 608a952 with the T15 working changes had SHA-256
`b0e604bfc0e3b66f32c2c6783c9b2b04325f732ad2c1f00bc16ad882f87b9479`.
Its compiled application classes and migration SQL matched the local build
output and repository SQL. The following checks used synthetic inputs only.

- An administrator provisioned the roles and empty database on a new PostgreSQL
  15.18 tmpfs container. The packaged PropertiesLauncher command above exited 0.
  V1 and V2 both recorded successful installation by nextsitrep_migrator.
  That restricted login owned users, saved_resources and flyway_schema_history.
  The administrator retained database ownership.
- A separate `java -jar` process used the local profile, a loopback-only HTTP
  listener and only nextsitrep_runtime for database access. The Compose health
  path `GET /actuator/health` returned HTTP 200 and UP. PostgreSQL showed only
  runtime client sessions apart from the observer. Migration versions,
  installers, checksums and success flags stayed unchanged.
- No generated database password or JWT signing key appeared in captured
  migration, backend or PostgreSQL output. The backend was stopped and the
  disposable container was removed. This exercised the packaged JAR locally.
  Deployed images, TLS, secret delivery and populated volumes remain unverified.

### Merge and rollout gates — outstanding for existing databases

The three workflow files on GitHub main matched the reviewed checkout by blob
SHA. [CI](../../.github/workflows/ci.yml) runs verification and calls
[dependency scanning](../../.github/workflows/dependency-check.yml).
[Maven submission](../../.github/workflows/dependency-submit-maven.yml)
can publish dependency metadata to GitHub on eligible pushes. None deploys
to AWS. This review covers repository workflows only.

**Hold development and production rollout** until the owner approves the
following sequence for each environment. The current
[development deployment script](../../scripts/deployment/deploy-aws-dev.sh)
builds and replaces the backend without a migration gate. It also exits
early when already at the target commit. Do not rely on a second invocation
to recover from a failed cutover.

1. Rehearse on an isolated synthetic database with the legacy ownership model.
   Verify backup restoration, agree on rollback criteria and inventory the
   database, schema, tables, indexes, constraints, sequences, functions,
   memberships, default privileges and explicit grants. Record baseline row
   counts and migration history without exporting user content.
2. Schedule a maintenance window, stop writers and drain old sessions. Keep
   database and schema control with the administrator. Provision distinct
   restricted roles and secrets. Transfer users, saved_resources and
   flyway_schema_history to the migrator in a reviewed transaction. Check
   dependent object ownership and remove unintended PUBLIC, membership and
   legacy grants. Avoid cluster-wide reassignment and preserve history.
3. Run the matching packaged job with only the migration secret. Require exit
   0, valid history, expected owners and exact effective runtime grants.
   Stop on failure. End the job and withdraw access to its secret before
   replacing the backend. Retire the old application credential path and
   rotate previously shared credentials under the approved recovery plan.
4. Start the runtime-only backend, verify health, database identity, data
   integrity and authenticated ownership with synthetic fixtures before
   updating the frontend or reopening traffic. Record evidence and owner
   sign-off. On failure keep traffic closed and follow the recovery plan above.
