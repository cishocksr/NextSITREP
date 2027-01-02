# T19 — PostgreSQL backup and recovery (R11)

## Scope and safety boundary

[Roadmap T19](../REMEDIATION_ROADMAP.md#L48) requires encrypted off-host
recovery, storage protection, named ownership, measured recovery objectives
and retention/access evidence. This runbook covers local logical recovery
of the PostgreSQL 15 V1/V2 database. AWS acceptance remains open.

Before T19 both Compose definitions used a named data volume. T11 tested
restart and T15 separated roles. Neither demonstrated recovery after loss of
the source. The [deployment plan](aws-deployment-plan.md#L106) proposed
backups and drills. No database dump/restore utility, schedule or verified
retention mechanism was found in the checkout.

Use trusted PostgreSQL clients (tested with 16.16 against server 15.18),
Python 3, OpenSSL with CMS AES-256-GCM and RSA-OAEP support, and a private
working directory outside Git and Docker build contexts. Use loopback-only
ports on an isolated trusted host. Never expose PostgreSQL publicly. The
tool pins TCP to loopback and requires [T18 verified TLS](T18_IMPLEMENTATION.md).
DB_HOST must match the certificate and passfile. DB_CA is the trusted database
CA path, independent of the archive encryption certificate. Use separate OS identities
and protected, ephemeral secret delivery. Disable shell tracing, debugging,
core dumps and sensitive statement logging. Do not pass secrets on command
lines or record row data, cookies or keys in evidence.

## Source preparation and backup

1. Verify the database, cluster, port and role inventory out of band. Require
   the [T15 roles and migrated schema](T15_IMPLEMENTATION.md). With psql
   connected as administrator to the approved source, use
   `\set ON_ERROR_STOP on`, then `\i scripts/database/backup-role.sql`
   once and `\password nextsitrep_backup` interactively with SCRAM.
   The backup login has CONNECT, public USAGE and SELECT on the three named
   tables only. It can read all private records. Keep it out of the backend.
2. Provide a dedicated owner-only libpq passfile (0600, single exact
   host/port/database/login record, no wildcards). Use a different file for
   the target migrator. Provision an approved RSA recipient certificate with
   independently pinned identity. Hold the private key separately with the
   recovery operator. Test escrow and rotation before relying on a backup.
3. Set the following shell variables to reviewed paths, ports and names.
   The commands below are run from the repository root. Reserve a private
   0700 backup directory on a filesystem supporting hard links. Prevent
   concurrent schema changes while backing up.

```bash
umask 077
python3 scripts/database/recovery.py backup \
  --db-host "$DB_HOST" --db-ca "$DB_CA" \
  --database "$SOURCE_DB" --port "$SOURCE_PORT" --passfile "$BACKUP_PASSFILE" \
  --directory "$BACKUP_DIR" --certificate "$RECIPIENT_CERT"
```

One pg_dump custom archive uses a consistent snapshot of users,
saved_resources and flyway_schema_history. The tool checks the public
relation inventory, reads the archive through pg_restore, encrypts it with
OpenSSL CMS and publishes a UTC timestamped 0600 file without overwriting
another backup. It checks the ciphertext read-back and emits the filename
and SHA-256 digest. Only accept exit 0. Record that digest **independently**
in a trusted, access-controlled manifest with source identity, snapshot
time window, schema/release and key IDs. A digest next to an untrusted dump
cannot establish origin. Treat restoration as execution of trusted SQL.

The CLI holds the dump and ciphertext in memory. Size and bound this job
before using it with larger datasets. Review the inventory after every
migration. Table selection does not capture arbitrary schema objects,
functions, extensions, other schemas, large objects, role definitions,
membership, ACLs, tablespaces, server configuration, WAL or secrets.
No point-in-time recovery is provided. Maintain reviewed provisioning
separately. Never export cluster password hashes as a substitute.

## Verify and restore

### Mandatory session isolation and cutover gate

Keep the restore target isolated from public ingress, background writers and automatic
service restarts throughout recovery. Before replacing a serving database, close all
traffic paths and drain the old application. Only an isolated synthetic drill may
leave an independent source serving. Do not point a live signer at restored data.

A backup can contain the exact session version of an otherwise revoked, unexpired
JWT. History checks and a healthy server cannot distinguish that snapshot. Before
starting the restored application, provision a fresh independent JWT_SECRET through
the protected runtime file. Never restore a prior signing key from a configuration
bundle. Stop every old signer and verifier. Reconcile password changes, disables and
other security decisions since the restore point before admitting users. Keep
affected accounts disabled if their current state cannot be established.

Before reopening traffic require the following evidence from the isolated rehearsal.

1. With a synthetic account, issue a session, capture a recovery point at that version,
   then revoke it and verify denial on the source. Retain the test credential only in
   protected test memory. Keep a second previously valid session as a control.
2. Confirm the restored row has the earlier version. While both test JWTs are still
   unexpired, require HTTP 401 from a protected endpoint with each old cookie and
   each bearer token separately. Require a fresh sign-in and successful authorized
   read under the new key. An expired probe, missing cookie or proxy rejection is
   inconclusive. Repeat the rehearsal if the evidence is missing.
3. Record only the result, opaque key-version reference, time and operator approval.
   Never print keys, JWTs, headers or account details. Keep traffic closed on any
   mismatch. Observe the [T26/T27](T26_T27_IMPLEMENTATION.md) and R14 restart holds.

### Restore steps

On the isolated recovery host, retrieve a trusted copy and manifest.
Supply the matching 0600 private key via a protected temporary mount.
Keep decryption access off the backup producer. Never accept a digest
recomputed from the received file in place of the trusted value.

```bash
python3 scripts/database/recovery.py verify \
  --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256" \
  --certificate "$RECIPIENT_CERT" --key "$RECOVERY_KEY"
```

Require exit 0 for digest, authenticated decryption, archive inventory and
read-through. Only a real restore establishes database usability.

1. On a **separate new isolated PostgreSQL 15 cluster**, have the administrator
   create a fresh database such as `recovery_drill01`. Confirm its identity
   independently and retain administrator ownership. Apply T15 roles.sql,
   new passwords and provision.sql. Do not run migrations yet. Do not
   connect the application, permit other writers or redirect the endpoint
   between preflight and restore. Never designate an existing application
   database. As its owner mark only the new empty target, for example
   `COMMENT ON DATABASE recovery_drill01 IS 'T19 isolated restore: recovery_drill01';`.
2. Set TARGET_DB to that name and enter the confirmation independently.
   The tool checks the prefix, confirmation, marker, active sessions,
   public schema inventory and restricted migrator. These checks complement
   isolation. They cannot prove physical host identity or prevent a race.

```bash
python3 scripts/database/recovery.py restore \
  --archive "$ARCHIVE" --sha256 "$TRUSTED_SHA256" \
  --certificate "$RECIPIENT_CERT" --key "$RECOVERY_KEY" \
  --db-host "$DB_HOST" --db-ca "$DB_CA" \
  --database "$TARGET_DB" --confirm recovery_drill01 \
  --port "$TARGET_PORT" --passfile "$MIGRATOR_PASSFILE"
```

3. Restore runs in one transaction without clean, create-database, ownership
   replay or ACL replay. The migrator owns restored objects. Close access
   and remove the temporary marker after recovery. Check history and rows
   **before** invoking the matching T15 packaged migration job. Require no
   pending or unexpected versions. Run that job to validate and regrant
   runtime permissions. Remove migration secret access. Provision a new
   backup login separately before an approved cutover.
4. Compare source evidence against restored row counts, approved protected
   checksums, indexes, constraints, Flyway versions/checksums and owners.
   Check effective grants, role memberships and PUBLIC access. Start the
   matching runtime-only release, verify health, sign in with synthetic
   fixtures and verify each account sees its own saved resources and notes.
   Record elapsed time, restore point, lost-write window and operator sign-off.
   Keep external traffic disabled until the session cutover gate above passes and the owner explicitly approves.

## Failures and storage protection

Exit 2 indicates CLI usage errors. Other nonzero exits block publication or
cutover. On failed backup preserve the last verified copy and alert the
operator. Quarantine suspect files, check storage, key identity, login,
privileges and tool versions without printing sensitive diagnostics.
After restore failure or mismatch keep the target isolated, investigate
and retry on a fresh target. Preserve the original database. Roll back
only to a schema-compatible release. For incompatible changes obtain
owner approval for a separate restore and reconcile intervening writes.
Never automatically drop data, repair Flyway history or reuse leaked keys.

The development Compose PostgreSQL entrypoint now checks the PGDATA mount,
15 version marker, control file and base directory before handing off to
the image. Missing or empty storage blocks initialization even if Docker
creates an empty replacement volume. This intentionally blocks first boot
on blank storage. Bootstrap separately under owner approval. Ensure the
guard script is present and readable before recreation. Alert on restart
loops. Local developer Compose remains bootstrap-capable. The guard cannot
identify a wrong but initialized cluster. Require a separate host check
of the expected volume ID, mount and cluster identity before starting Docker
services. Existing hosts were not modified.

## Proposed policy and release gates

- Assign a database/recovery operator and alternate with an escalation
  channel. Owner approval and names remain outstanding.
- Following the existing plan, propose a maximum 24-hour active-write RPO,
  four-hour end-to-end RTO and 14-day logical retention. Schedule more
  frequently than the RPO (for example every 12 hours while writable),
  before releases and before scheduled shutdown. Alert independently on
  failure or stale copies. These are targets, not demonstrated service levels.
- Transfer ciphertext over authenticated transport to private off-host
  storage with separate write, recovery and key permissions, versioning,
  server-side encryption and reviewed deletion controls. Verify remote
  checksums, deny unauthorized reads/deletion, audit access and prove expiry
  including older versions. Align backups with privacy and deletion policy.
- Before AWS rollout, rehearse host replacement, missing/wrong storage,
  key recovery, rollback, off-host retrieval and restore at representative
  size. Measure loss and downtime including detection, provisioning and
  traffic recovery. Review resource limits and T18 TLS. No schedule, cloud
  resources, lifecycle, alerts or automatic recovery were enabled here.

## Local evidence — 2026-12-29

Branch `ops/t19-postgresql-backup-recovery`, main baseline `76c09ea`
(PR #38, following PR #37). Run from the root with Docker, Java 21 selected
via JAVA_HOME, a current T18 packaged JAR and the tools above. The harness now includes TLS. The evidence below records the earlier T19 run:

```bash
python3 -Bu scripts/ci/test-recovery.py
```

The harness uses the pinned T11 PostgreSQL image, tmpfs data directories,
loopback-only ports and freshly generated secrets. It requires no real
connection settings. The JAR matched the T15 rehearsal SHA-256. No
application code, dependency or CI gate changed.

| Local check | Observed result |
|---|---|
| Complete rehearsal | Exit 0, PostgreSQL 15.18 on two separate disposable instances |
| Source | Packaged Flyway V1/V2, two registered synthetic users, two saved records sharing an external ID, distinct notes |
| Archive | 8,306 bytes encrypted, 0600, SHA-256 read-back, CMS decrypt and pg_restore read-through passed |
| Restore | Source removed first. New administrator-owned database, migrator-owned tables, history and complete application rows matched before regrant |
| Schema | Index and constraint comparison passed. V2 rejected the legacy branch value on both databases |
| Runtime | T15 job reapplied grants, runtime-only backend healthy, both logins returned only their original saved record including notes and timestamps. Rows and history still matched |
| Privileges | Effective database CREATE/TEMP, public CREATE, history writes and owner-column UPDATE absent for runtime. Notes/timestamp updates, user INSERT and resource DELETE granted. Source backup role absent on target |
| Negative cases | Invalid backup password produced no archive. Truncated file, source target, unmarked fresh target, repeat restore into populated target and empty PGDATA all refused |
| Storage | Initialized tmpfs passed the guard with a stubbed final handoff. Synthetic development Compose render verified entrypoint and read-only script mount. No AWS host, missing EBS device or live Compose restart was tested |
| Cleanup | Both rehearsal containers removed, temporary directory containing keys, passes, logs and archives removed. Generated secret checks passed on captured outputs |
| Timing | 0.19 s for the restore CLI including validation. 9.29 s from starting target provisioning through two authenticated reads, including the extra safety checks. Excludes detection, off-host retrieval and traffic cutover |

The initial attempt stopped on a textual difference in the V2 CHECK.
An isolated schema diagnostic showed PostgreSQL casting the array to text[]
versus casting each element to text. The harness accepts only those two
specific renderings of the same ordered values and tests rejection directly
inside a rolled-back transaction. The corrected run completed once. The
timings describe a tiny synthetic fixture and cannot establish AWS RPO/RTO.

Additional isolated checks rejected an unset PGDATA, a 0644 archive and
a modified CMS authentication tag even with a matching recomputed digest.
Shell syntax, Python parsing and `git diff --check` passed.
