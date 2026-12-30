# T18 — PostgreSQL transport and secret delivery

Local implementation evidence, 2026-12-29. Branch
`security/t18-database-transport-secrets` from `main` at `4d06fb5`.
[R10, R01 and R03](../AUDIT_RECONCILIATION.md#r10) and
[T18](../REMEDIATION_ROADMAP.md#L47) require verified transport, environment
separation, rotation and evidence that secrets stay out of images and logs.
R10 and deployed acceptance remain open.

## Findings and client contract

The development Compose definition supplied administrative and application
passwords, JWT and provider credentials via environment interpolation.
PostgreSQL used image defaults for TLS and authentication. A private network
alone did not establish server identity. Deployment JDBC and the T15 launcher
accepted URLs without TLS. T19 encrypted the archive but libpq could still
negotiate an unverified connection. The old deployment script read a second
VA environment file and had no migration gate.

- The [storage guard](../../scripts/database/require-pgdata.sh) retains
  T19 checks and requires PostgreSQL TLS 1.2 or later with a server certificate
  and key. [HBA](../../scripts/database/pg_hba.conf) permits OS postgres to
  maintain the cluster locally through peer authentication. TCP accepts only
  the T15 runtime and migrator and T19 backup identities using hostssl and
  SCRAM-SHA-256. Other TCP is rejected. Each role still needs its own database
  grants. Restrict access to other databases separately. No database port
  is published in development deployment Compose.
- The deployed backend and packaged migration launcher require the exact
  parameter order below, an absolute CA path and no other URL options.
  Replace the database name only with a reviewed identifier. Deployment
  startup also checks the actual JDBC session in pg_stat_ssl. H2 test
  migrations and local profile selection remain separate.
- For T19 backup/restore use `--db-host postgres --db-ca /run/nextsitrep/db-ca.crt`
  plus the [existing archive and database arguments](T19_IMPLEMENTATION.md).
  The supplied host is the expected certificate and passfile name. The
  actual TCP destination stays 127.0.0.1 via PGHOSTADDR. Run in an approved
  isolated job sharing the database network namespace or using a protected
  local forward. Do not publish a database port to make this work. Use
  separate 0600 passfiles matching that name, local port, database and login.
  Client tools must support SCRAM and verify-full. The archive recipient
  and database CA are separate trust decisions.

```text
jdbc:postgresql://postgres:5432/nextsitrep?sslmode=verify-full&sslrootcert=/run/nextsitrep/db-ca.crt
```

References used for [PostgreSQL 15 TLS](https://www.postgresql.org/docs/15/ssl-tcp.html),
[HBA rules](https://www.postgresql.org/docs/15/auth-pg-hba-conf.html),
[pgJDBC](https://jdbc.postgresql.org/documentation/ssl/),
[libpq verification](https://www.postgresql.org/docs/16/libpq-ssl.html)
and [host versus hostaddr](https://www.postgresql.org/docs/16/libpq-connect.html).

## Certificate and credential custody

Have the approved issuer sign a dedicated server leaf with serverAuth and a
DNS SAN matching the exact service name (postgres). Include intermediates
after the leaf. Validate the chain, hostname, key match and validity dates
offline. Never distribute the CA signing key. Use independent trust and
credentials per environment. Stage the following outside Git and build
contexts on restricted ephemeral storage before container creation.

| Consumer | Required inputs |
|---|---|
| PostgreSQL | /run/nextsitrep/pg/server.crt and server.key only in its read-only TLS directory. Key owned by the actual container postgres UID, mode 0600. Confirm parent directory traversal and file ownership on the selected host. No bootstrap password in steady state. |
| Backend | Three individual read-only files in /run/nextsitrep/runtime named spring.datasource.password, jwt.secret and va.api.key. Use UID 10001 and mode 0400. Also mount /run/nextsitrep/db-ca.crt read-only. |
| Migrator | Same public CA and verified URL. Only the migration password via stdin redirected from a private one-line file. No application key or admin login. |
| Backup | Read-only backup login passfile, CA and public encryption recipient. No decryption key. |
| Recovery | Separately approved temporary migrator passfile, CA, trusted manifest and restricted recovery key on an isolated host. |

Development uses [Spring config trees](https://docs.spring.io/spring-boot/reference/features/external-config.html).
Supply single-line values without trailing whitespace. Use an independent
random Base64 JWT secret of at least 32 decoded bytes. Preserve the legacy
key rejection. File imports do not prevent a privileged operator from
overriding Spring properties. Keep launch environments allowlisted. Exclude
command-line overrides, debugging, property dumps, tracing and secret-bearing
build arguments. The application checks required settings and rejects known
alternate credential inputs. A configured VA key still requires separate
provider acceptance. No provider was contacted.

Restrict /etc/nextsitrep/compose.env to POSTGRES_DB and CORS_ALLOWED_ORIGINS.
Replace legacy secret-bearing environment files through the approved secret
transition. Never print resolved secret configuration. Materialize secret
files with a host identity scoped to that environment and purpose. Keep
application containers away from instance credentials and the Docker socket.
Neither the host retrieval agent nor IAM changes are included.

### AWS decision for owner approval

For restricted synthetic development, standard SSM Parameter Store
SecureString is a cost-conscious option if the owner accepts manual rotation
and can verify access controls. Standard parameters carry no additional
parameter fee. Advanced tiers, throughput and KMS may incur charges. Prefer
Secrets Manager for production database passwords and other managed secret
lifecycles. AWS pricing examples use $0.40 per secret per month plus usage.
Confirm region, key, request and rotation costs first. Self-managed
PostgreSQL needs a tested rotation integration. Storage alone cannot change
its passwords. No service was provisioned. See the
[AWS comparison](https://docs.aws.amazon.com/systems-manager/latest/userguide/systems-manager-parameter-store.html),
[Systems Manager pricing](https://aws.amazon.com/systems-manager/pricing/)
and [Secrets Manager pricing](https://aws.amazon.com/secrets-manager/pricing/).

## Local development

Local .env templates are developer scaffolding only. The default local
Compose file now binds PostgreSQL to loopback and requires an explicit
bootstrap password. It does not enforce TLS by itself. For packaged migration
use the TLS overlay on a fresh local cluster. Set POSTGRES_USER to postgres,
set LOCAL_DB_TLS_DIR to an absolute external directory with server.crt,
server.key and ca.crt, and use a temporary leaf with DNS SANs localhost and
postgres. Check the mounted key permissions as above. Use the same overlay
for each invocation. Do not attach an existing volume for initial testing.

```bash
export COMPOSE_FILE=docker-compose.yml:docker-compose.local-tls.yml
docker compose up -d postgres
```

Use OS postgres for local socket maintenance. Follow [T15](T15_IMPLEMENTATION.md)
for roles and grants. For host Java use localhost, the bound port, the actual
database and the absolute ca.crt path in the verified URL. Use that same
URL for a direct local backend launch. The Compose overlay supplies the
internal postgres URL. The T11 in-process migration fixture remains isolated
from the packaged launch path. The local overlay was rendered only.

## Deployment hold and T22 handoff

1. Approve the account, identities, secret scopes, certificate issuer,
   monitoring owner and maintenance window. Verify independent encrypted
   backup retrieval, previous release compatibility and emergency access.
2. Confirm host volume and cluster identity. For a fresh volume use a
   separately reviewed isolated bootstrap with OS postgres peer access
   and SCRAM. Never bypass the T19 guard on a deployed volume. For existing
   clusters, verify that the postgres role and OS mapping work, inventory
   grants, transfer reviewed tables and history per T15, and rotate old
   non-SCRAM credentials before enforcing HBA. Avoid administrative lockout.
3. Stage files, validate permissions and start the database with the new
   HBA and server arguments. Confirm live TLS, hostname, denials and T19
   backup access. The current app-only deployment script does not recreate
   PostgreSQL. Updating the shell script mount alone cannot activate TLS.
4. Quiesce writes, take and verify a pre-change off-host backup, run the
   matching T15 release job and validate history and effective grants.
   Withdraw its credential. Start runtime only, verify health and authenticated
   ownership, then admit frontend traffic after owner approval.
5. T22 must enforce these gates, immutable artifacts, admission and rollback.
   The current script checks file presence and still lacks orchestration.
   Do not use it alone to perform this transition. On failure keep traffic
   closed. Use a compatible verified release retaining TLS and restricted
   grants, or restore separately using T19. Never re-enable plaintext,
   administrative backend credentials or a compromised key.

### Renewal and rotation

Assign an on-call owner. Monitor certificate expiry and failed refresh
outside the host, for example at 30, 14 and 7 days. For CA rotation distribute
overlapping trust first, rotate the leaf/key pair, reload or recreate safely,
reconnect all clients, test the new chain and then retire old trust. File
bind mounts can retain old inodes after replacement. Recreate consumers and
verify live sessions. Monitor both ends of the rotation.

Rotate each login independently in a controlled window. Drain pools, change
the SCRAM password via an approved protected channel, refresh only the
relevant file, recreate the consumer and verify new access and old-password
failure. Revoke stale sessions. Rotate JWT secrets separately, expect sign-in
again and verify prior sessions fail. Rotate provider keys with the issuer.
Document version identifiers and dates without values. Prove historic key
non-use or retirement in every deployed environment. Use newly issued
credentials during recovery.

## Local verification evidence

With Java 21, Docker, OpenSSL, Python and PostgreSQL client tools available,
run from the checkout with JAVA_HOME pointing at Java 21.

```bash
(cd backend && ./mvnw clean verify -B -ntp)
python3 -Bu scripts/ci/test-recovery.py
```

- Java 21 verification exited 0 with 316 tests, zero failures, errors or skips.
  JaCoCo reported 91.19% instructions, 78.11% branches and 90.67% lines.
- One completed coordinated rehearsal exited 0. Earlier attempts stopped
  during Docker certificate staging and strict HTTPS fixture validation.
  The final harness streams temporary material directly into tmpfs and
  checks authority identifiers and chains with strict OpenSSL verification.
- Two disposable PostgreSQL 15.18 servers used the deployment guard and HBA,
  ephemeral certificates, loopback bindings and fresh credentials. The
  packaged migrator and aws-dev profile backend succeeded. Embedded test
  HTTPS enabled Secure cookies. Health returned 200 UP and pg_stat_ssl
  confirmed runtime encryption. Two users saved distinct notes.
- Plaintext, missing CA, unrelated CA, hostname mismatch, insecure launcher
  URL, missing runtime password, stale password after rotation, migrator
  username, injected administrator password, role escalation, DDL and
  history changes were refused. Backup preflight rejected invalid credentials
  and missing, wrong or mismatched trust. Encrypted output was 8,294 bytes.
- After source removal, the restore command took 0.19 s. Target provisioning
  through authenticated reads took 10.14 s. Complete rows, history, indexes,
  constraints, ownership and grants matched T19 checks. The original JWT
  failed under the independent target key. Both accounts authenticated again
  and saw only their own saved records. Unsafe targets, damaged archive and
  empty storage were refused. Temporary containers and working files were
  removed. These small synthetic timings do not establish recovery objectives.
- The harness checked captured output for generated credential values.
  Synthetic Compose rendering verified no secret interpolation in the
  deployment model, only four backend mounts and no database port publication.
  Both Docker ignore lists were reviewed and tightened. The packaged JAR
  contained no key, environment or certificate file entries in the checked
  formats. No image was built or inspected layer by layer. No AWS host,
  live secret, IAM scope, provider, proxy, certificate renewal, backup
  lifecycle or off-host recovery was tested. R10, T18 operational evidence,
  T19 operational recovery and T22 delivery remain open.
