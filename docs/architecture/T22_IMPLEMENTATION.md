# T22 — Development release and rollback

2026-12-30 · R07, R10, R11 · baseline 12b3135 (PR #40). Local evidence only.
**Hold AWS rollout.** T22 requires an owner-operated Development rehearsal,
verified release provenance and a real compatible rollback. None took place.

## Architecture and decisions

Previously deploy-aws-dev.sh fetched a moving main, fast-forwarded the
checkout, rebuilt both applications and exited successfully at equal HEAD.
A failed build or interrupted replacement after the fast-forward could
therefore look complete on retry. The script skipped database preparation,
backup and migration. HTTP alone could pass with broken persistence.
The three existing GitHub workflows run CI, dependency scans and dependency
submission. No deployment workflow was added. Hosted CI remains mandatory.

[release.py](../../scripts/deployment/release.py) now selects local immutable
image IDs with a matching revision label. The launcher never fetches, builds,
pulls, initializes storage, restores a database or admits traffic. The owner
stages and authenticates the artifacts first. A revision label alone cannot
establish provenance. The release gates depend on reviewed root-owned inputs,
a dedicated host, administrative access to Docker and a single operator lock.
Keep maintenance isolation in place across separate commands. The directory
lock covers each command and the journal records intermediate outcomes.

## Proposed AWS Development procedure

These are future operator actions, subject to separate approval. Use the
Development account only, a dedicated Linux host, local Docker socket,
Compose v2 or newer, Git, Python 3.11+, OpenSSL with CMS, util-linux nsenter,
PostgreSQL 16 client tools and PostgreSQL 15 server. Do not run the release
wrapper against a workstation. No credentials belong in shell arguments,
configuration diagnostics, Git or image builds.

1. Confirm the account, region, host, customer isolation, maintenance window,
   backup operator, recovery decision authority and application rollback
   target. Verify signed release provenance and required hosted gates. Stage
   clean main at /opt/nextsitrep/app with HEAD and the independently refreshed
   origin/main tracking ref equal to the full approved SHA. The release
   controller must already be installed at that revision. Retain the old
   checkout/configuration independently. Preserve the prior frontend/backend
   containers stopped until the prepare step archives both images.
2. Stage the exact reviewed backend and frontend images with
   org.opencontainers.image.revision set to that SHA. Record Docker image
   IDs including sha256 prefix, separate from registry manifest digests.
   Confirm architecture, no embedded secrets and rollback availability.
3. Verify approved EBS identity, filesystem, mount and Docker data location
   **before starting Docker**. Record the existing Docker volume name and
   PostgreSQL system identifier from independent inventory. Check recovery
   space and resource headroom. Keep the named volume stable. Stop on any
   discrepancy. The controller compares the live mount and PostgreSQL
   identifier but cannot prove EBS identity or the AWS account.
4. Stage the [T18 files](T18_IMPLEMENTATION.md) and backup prerequisites below.
   Close all ingress by a separately approved operation. The project tunnel
   must be stopped. Keep the database running. Stop frontend and backend,
   drain workers, revoke other write paths and keep new sessions out. The
   controller checks application state and active database clients at the
   change boundary. It does not enforce an external maintenance window.
5. Execute preflight and prepare with the appropriate mode below. Preserve
   the encrypted configuration bundle, export previous images to protected
   storage and establish an independently verified recovery point **before**
   changing ownership, credentials, HBA or TLS. A failed gate stops the run.
6. For legacy only, perform the transition and controlled database cutover
   described below. For an already hardened installation use normal prepare.
7. Apply the release. Confirm the recorded protected database identity,
   migration and health results, review logs through a redacted channel and
   perform a separate owner browser check. Preserve the release journal and
   artifact hashes. Only the owner can authorize a later traffic change.

### Protected operator inputs

Use a root-owned 0700 /var/lib/nextsitrep/releases on encrypted persistent
storage. Use 0600 root-owned regular files under /etc/nextsitrep:

- compose.env contains only POSTGRES_DB and CORS_ALLOWED_ORIGINS.
- previous.cms is the separately sealed previous configuration, including
  its reviewed Compose definition and protected references to credential
  versions. The recovery operator verifies its contents separately. Never
  bring the private recovery key onto the deployment host.
- release.json must contain exactly the fields below. Derive expected
  values from trusted inventory and the approved release manifest. Hash
  the file bytes, including any final newline. The host and cluster values
  are identifiers. Do not publish the filled manifest.

```json
{
  "environment": "aws-dev",
  "commit": "<40 lowercase hex>",
  "backend": "sha256:<image ID>",
  "frontend": "sha256:<image ID>",
  "database": "<database>",
  "volume": "<existing Compose volume name>",
  "cluster": "<decimal PostgreSQL system identifier as a string>",
  "host_id": "<SHA-256 of /etc/machine-id>",
  "config": "<SHA-256 of compose.env>",
  "compose_sha256": "<SHA-256 of docker-compose.aws-dev.yml>",
  "previous_config": "<SHA-256 of previous.cms>",
  "postgres_uid": 70,
  "runtime_uid": 10001,
  "operator_uid": 0,
  "min_free_bytes": 4294967296,
  "traffic_closed": true,
  "recovery_ready": true
}
```

The example UID and storage reserve must be checked against the selected
image and workload. Size the reserve for the dump, previous artifacts,
recovery and temporary allocations. No unreviewed defaults are inferred.

Under /run/nextsitrep provision the following on protected transient storage:

- pg/server.key (0600 owned by the actual postgres UID), pg/server.crt,
  db-ca.crt and recipient.pem (public archive encryption certificate). Allow
  traversal only as needed. The controller verifies key match, server chain,
  postgres hostname, certificate modes and at least seven days remaining.
- runtime/spring.datasource.password, runtime/jwt.secret and runtime/va.api.key
  owned by UID 10001, mode 0400. No other credential mounts for the backend.
- migration.password, backup.pass and smoke.json, 0600 root only. The
  passfile has one record for postgres:5432, the application database and
  nextsitrep_backup. smoke.json contains email, password, externalId and
  notes for one approved **synthetic** account with a previously saved
  record. The fixture must exist before the recovery point. Keep it outside
  customer workflows. Only this fixture is streamed into the frontend
  verification process. Do not use personal data or provider traffic.

### Commands and recovery gate

Run the reviewed wrapper in a protected root operator session on the
dedicated host. SHA and POINT below are nonsecret reviewed identifiers.
Use the normal path **or** the legacy path, never both for one release.

```bash
cd /opt/nextsitrep/app
release() { scripts/deployment/deploy-aws-dev.sh --environment aws-dev --commit "$SHA" "$@"; }
# Existing T15/T18 installation
release --dry-run
release --action prepare
# Alternatively, legacy non-TLS installation only
release --action dry-run-legacy
release --action prepare-legacy
```

Dry-run is the default. It performs read-only validation without fetching,
writing deployment state, creating files, launching jobs or stopping services.
Prepare checks quiescence, preserves previous image IDs, image archive and
sealed configuration, then records the encrypted backup name and SHA-256.
No private key is needed for this operation. The normal path uses nsenter
with only the database container's network namespace, the host's protected
passfile and T19 verify-full clients. PGHOSTADDR stays loopback. The host
must have that capability. Do not publish a database port or mount the Docker
socket in an application to work around network restrictions.

Independently transfer the archive off-host, verify its digest from the
trusted journal, decrypt, restore into an isolated marked target and compare
rows, history and permissions using the [T19 procedure](T19_IMPLEMENTATION.md).
Verify access controls, retention and restore timing. Only after successful
review have the authorized operator provide /etc/nextsitrep/recovery-verified.json
with exactly commit, cluster, database, sha256, restored and off_host.
The first four values must match the release and archive. The last two must
be boolean true. This file records operator attestation, not automatic proof
of cloud storage. Set POINT to the independently verified archive digest.
Maintain the writer freeze through cutover. If writes resume, stop and
establish a fresh approved recovery point.

### Existing legacy database only

The one-time prepare-legacy export uses the existing local OS postgres
identity through /var/run/postgresql inside the expected container. No TCP
password, insecure T19 flag or plaintext dump file is needed. T19 checks
and seals the custom archive in memory. Stop for a separate reviewed plan
if the host, administrator, auth rules, schema or table ownership differ.
The transition supports only the dedicated three-table layout with postgres
ownership and no existing NextSITREP roles. Review all other grants,
extensions and database dependencies before approval.

```bash
release --action transition --verified-backup "$POINT"
```

The controller supplies identity and approval checks, obtains exclusive
table locks without waiting and composes [transition.sql](../../scripts/database/transition.sql)
with existing T15/T19 role and grant SQL in one transaction. Do not execute
the SQL template by itself. Unexpected application grants abort the change.
The administrator retains database ownership. The migrator owns both tables
and Flyway history. The backup role receives SELECT only. The runtime
receives its object grants after successful packaged migration.

At awaiting-tls-cutover, separately set SCRAM passwords through protected
interactive psql password prompts for nextsitrep_migrator,
nextsitrep_runtime and nextsitrep_backup. Check OS postgres peer access
before retiring legacy access. Recreate **only** the reviewed database
service on the independently verified existing volume with T18 mounts,
HBA and the T19 guard. Verify system identifier, preserved rows, TLS identity,
plaintext refusal, restricted logins and backup access. Do not run general
Compose up, initialize storage or change traffic. No part of the controller
performs this sensitive host cutover automatically.

### Apply, interruption and rollback

```bash
release --action apply --verified-backup "$POINT"
```

The one-shot candidate reads the migration password from stdin, mounts only
the public CA, runs Flyway migrate and validate and exits. The orchestrator
checks successful history and records its fingerprint. Only then does it
start the pinned backend and wait for health, followed by Next readiness,
CSRF, login and exact saved-resource/notes retrieval through the rewrite.
Database and tunnel services are excluded from application updates. Migration
has a 300-second limit, backup and image export 600 seconds, service launch
180 seconds and readiness 120 seconds per service. No automatic success on
timeout. A timeout requires checking for surviving jobs before intervention.

- verified-traffic-closed means internal checks passed. At the same SHA,
  apply rechecks schema, running image IDs, health and authenticated data.
  No rebuild or replacement occurs. A failed recheck blocks acceptance.
- migrated and backend-ready can resume after revalidation. Transitional
  states such as migrating or starting-backend are ambiguous after interruption.
  Stop, inspect the journal, verify containers and Flyway independently,
  preserve evidence and obtain owner approval for reconciliation. Repeated
  prepare cannot overwrite an existing journal. Never edit a phase to force
  progress. Keep the previous artifacts and record an approved recovery plan.
- A failed migration, failed health or failed smoke check leaves traffic closed.
  Do not infer rollback safety from a Git SHA. For an explicitly approved
  application rollback stop writers and services again, ensure the old
  images are still locally available by ID, and use:

```bash
release --action rollback --rollback-to "$PREVIOUS_SHA" --verified-backup "$POINT"
```

The prior release must already have a verified journal matching the saved
image IDs, host, configuration, volume, database and current Flyway history.
The owner must independently confirm compatibility and absence of manual
schema drift. Rollback starts the prior applications and reruns health and
persistence checks. It never runs reverse migrations. A legacy release
without a secure journal cannot be restarted automatically. Different
history or configuration requires a separate recovery decision. For
incompatible changes, quantify lost writes, obtain explicit authorization
and follow T19 on a new isolated target. There is no restore action here.

### Mandatory rollback session gate

Keep all ingress closed and old processes drained. Stage a fresh independent
runtime signing key before starting the rollback target. Never replay an archived
jwt.secret, even for a compatible image rollback. If rotation conflicts with the
approved configuration or journal, stop and obtain a separately reviewed recovery
plan. Never bypass the compatibility checks. Reject a release that cannot enforce
the current account disablement, version, issuer and audience requirements.

For any database restoration, follow the [T19 session isolation and cutover gate](T19_IMPLEMENTATION.md#mandatory-session-isolation-and-cutover-gate)
including the same-version revoked-token rehearsal and reconciliation of security
changes. For every rollback, require rejection of unexpired pre-rollback JWTs
through cookie and bearer paths, then verify a fresh session and ownership.
Record only pass/fail and an opaque rotation reference. No key or token belongs
in a command argument, log or release journal. Health and smoke checks alone
do not authorize traffic. Keep traffic closed until the owner signs off on these
results and the T13/R14 restart holds have elapsed.

### First-time bootstrap

A blank host has no previous release or recovery point. Do not use this
existing-installation controller. Separately authorize and identify new
storage, initialize PostgreSQL 15 once in isolation, record its system
identifier, provision T15 roles, SCRAM and T18 TLS, run the packaged job,
provision T19 backup access and create a synthetic fixture. Verify off-host
recovery and establish the first secure release record under owner review.
Missing or mismatched retained storage is never a bootstrap signal.

## Local evidence and limits

The normal Dockerfiles built Git-exported application sources from 12b3135
with synthetic .env and key markers in temporary contexts. The Dockerfiles
retained their build gates. Candidate image IDs:

- Backend `sha256:fd16b78b80c990489936d8a7d755217f041d0df6ef4bebb60b5be7ebf1d36820`
- Frontend `sha256:1e13483b610c225135c54264de5e2066771e2301cb5bbab26b7991fcfefb099a`

The [drill](../../scripts/ci/test-deployment.py) accepts --commit, --backend,
--frontend and --canary (path to the synthetic build marker). Use a separate
temporary directory per build, export the reviewed backend and frontend
trees with git archive, place one randomly generated marker in .env and
diagnostic.key in both exported trees, and build each with the repository
Dockerfile and org.opencontainers.image.revision label. Pass the full IDs
from docker image inspect, not tags. Select Java 21 and run from the root.

```bash
python3 -B -m unittest discover -s scripts/deployment -b
python3 -Bu scripts/ci/test-deployment.py --commit "$SHA" --backend "$BACKEND_ID" \
  --frontend "$FRONTEND_ID" --canary "$MARKER_FILE"
```

One completed local run exited 0. An earlier attempt stopped during restore
fixture setup because the temporary certificate had moved. The corrected
fixture shares the temporary file inside the private drill directory.
Both projects were removed. The local run used a random Compose project,
fresh labeled volumes, the local TLS overlay model with test-only isolation
overrides, and the real storage/TLS entrypoint. The synthetic legacy server
had only a random loopback host binding. Its initial V1 fixture used a
temporary SCRAM admin over isolated local TCP. The transitional backup
itself used only the Unix socket. PostgreSQL 15.18 recovered all three
tables into a separate TLS instance and matched every fixture row before
ownership transition. The original cluster then started under TLS, applied
V2 (including the legacy branch conversion), retained the migrator owners
and showed an encrypted runtime session. The real Next frontend and Spring
backend passed login and private-note retrieval twice without replacing
containers. A fresh T19 encrypted backup over verified TLS passed verification.

The local backend used the local profile and dedicated read-only runtime
volume. The migrator used stdin and a CA mount. Backup credentials stayed
on the host. Eight backend and ten frontend image layers, history, metadata,
build output and inspected runtime diagnostics contained no tested markers.
This is a synthetic marker check, not a universal secret scan.

Sixteen offline tests covered missing and wrong storage, missing files,
mount separation, locking, dry-run behavior, backup and migration failure,
interruption, unhealthy services, rejected smoke, repeat SHA, compatible and
incompatible rollback decisions and unsupported restoration. Prior release
selection and rollback were simulated. The legacy fixture had no older
secure release to archive. New storage was exercised only in disposable
fixtures. No live host bootstrap, AWS preflight, nsenter operation, external
traffic switch, off-host evidence, prior image rollback or hosted CI run was
performed. Those remain owner gates.

## Standard CI and separate rehearsals

[Backend CI](../../.github/workflows/ci.yml) runs the deployment controller
regressions from the repository root immediately after checkout on pushes
and pull requests targeting `main` or `develop`.

```bash
python3 -B -m unittest discover -s scripts/deployment -b
```

A nonzero exit fails Backend CI, which prevents the Quality Gate from passing.
The first hosted run is pending PR review. The full Docker deployment and
recovery rehearsals remain outside the standard PR pipeline.

For recovery, consider a separate manual and scheduled job after image builds
and before a release or database change. Start with
a 10–15 minute budget for clean builds and approximately 1–3 minutes for
the drill with cached images. These are planning estimates, not hosted
runner timings. Require disposable runners, no cloud credentials, cleanup
and redacted artifacts.
