# NextSITREP remediation roadmap

Proposed **2026-11-05**, for review only. Baseline: commit **a6a7fdc** and the [consolidated register](AUDIT_RECONCILIATION.md). **No fixes, dependency changes, infrastructure or deployment are authorized by this document.** Existing C1/H1/H2-A protections must remain; H2-B requires the narrow R04 correction and affected-framework review. Keep the Next frontend and Spring backend separate.

Each numbered task is a reviewable change or evidence exercise with its own acceptance criteria. Prefer one task per PR; split further when a task crosses owners or cannot be verified independently. Dependencies below concern implementation order, not permission to implement now. Complexity **S** = bounded change/check; **M** = several related files or a focused integration test; **L** = integration work requiring smaller reviewed execution steps. These are relative estimates, not promised delivery dates.

## Acceptance stages

1. **G0 — approve the plan:** settle server topology, restricted synthetic Development scope, budget, database/recovery ownership and ingress identity. No AWS provisioning until separately approved.
2. **G1 — verified release candidate:** supported dependency baseline, nonces on HTML errors, effective CI/scanners, tested non-root images, Java 21 execution and actual PostgreSQL regression evidence. Passing local checks are the starting point, not this gate's completion.
3. **G2 — accepted AWS Development:** approved least-privilege delivery plus verified HTTPS/shared-origin/peer/secret/DB boundaries, restore/rollback, monitoring/capacity, and live-provider quota/readiness. Stub-only private verification may happen before live-provider acceptance. Restricted Dev contains synthetic data and named testers; it is not a public launch.
4. **G3 — public Production candidate:** all Production-Yes findings in the register closed or given an explicit reviewed alternative with equivalent protection, including authentication/privacy, trustworthy discovery and accessibility evidence. Rehearse promotion into the separate Production account; no production secrets/data copied into Development.
5. **G4 — measured improvement:** optional performance, cleanup and product decisions. Elevate a task if capacity tests or new evidence reveal a blocker. Do not add Redis, Kubernetes, service decomposition or paid controls merely for hypothetical scale.

The existing [H2-C staged plan](architecture/aws-deployment-plan.md) supplies infrastructure detail. Its steps are proposals, not completed deployments. A $30–40 target is not an authorization to omit backups, SSR, TLS or monitoring. Requote the approved model before provisioning; scheduled Development is an alternative to an unrealistic always-on budget, not a database deletion policy.

## First changes: establish a trustworthy release candidate

| Task | Register | Small implementation/evidence unit | Required acceptance test | Complexity / dependency |
| --- | --- | --- | --- | --- |
| T01 | R09, R10, R48 | Record the approved running-Next topology, synthetic tester access, cost ceiling/schedule, database owner and superseded static-export recommendation. Decide safe documentation versioning separately from app changes. | Build route output and nonce requirements agree with the diagram; clean checkout contains approved onboarding material; no secrets tracked. | S; G0 decision first. |
| T02 | R05 | Patch the frontend framework/lockfile to a currently supported compatible baseline after advisory review; keep the change focused. | Frozen resolution/SCA, existing 28 tests, lint/format/types/build, Next HTTP nonce/API regressions; image smoke after T08. Record conditional advisories explicitly. | M; no unrelated upgrade sweep. |
| T03 | R05 | Patch the Spring BOM/dependency baseline on its own supported compatibility path. | Java 21 `clean verify`, 70% gate, security headers/CSRF/JWT/cookies/proxy tests; inspect packaged resolutions and scanner output. | M; separate from T02. |
| T04 | R04 | Close the overly broad Next Proxy exclusions without weakening nonce/script policy or caching personalized HTML. | HTTP tests for `/`, ordinary missing routes, `/favicon.ico-extra`, `/favicon.ico/not-an-icon`, `/_next/image-extra`, real assets/API, error paths and fresh matching nonces. | S–M; rerun against T02 baseline. Production gate even though restricted Dev can test first. |
| T05 | R07 | Add the existing frontend test/check commands to required CI jobs, using an explicitly tested pinned runtime. | A deliberately failing test fails the PR job; lint/format are read-only; types/build pass and logs identify the runtime/commit. | S; no application refactor. |
| T06 | R07, R47 | Run backend `verify`, not just `test`, under Java 21 and publish coverage/results. | Current suite passes; a controlled below-70% candidate fails the gate; no skipped tests or lowered threshold; packaged artifact identified. | S; T03 when dependency baseline changes. |
| T07 | R06, R44 | Make lock-aware frontend/backend vulnerability checks fail visibly; remove blanket script trust and distinguish inventory/update reporting from SCA. | Approved dependency scripts only; invalid scan invocation fails; vulnerable fixture or controlled scanner-policy case fails; evidence contains actual resolved artifacts. | M; T02/T03 inform baseline and any time-bounded exceptions. |
| T08 | R08 | Harden only the frontend image/context: safe env exclusions, tested pinned runtime, minimal runtime files and non-root execution. | Real target-architecture build; no environment secrets in context/image; nonce SSR/API works non-root with declared writable paths and clean SIGTERM. | M; T02. Do not assert ARM compatibility from a source build. |
| T09 | R08 | Harden only the backend image/context and wrapper integrity; pin tested runtime provenance and run non-root. | Java 21 image startup, H2-A rejection tests, HTTPS/health behavior, no secret layers, bounded shutdown and actual architecture compatibility. | M; T03/T06. |
| T10 | R13, R45 | Commit a saved-resource service test slice proving two-user ownership, duplicate/error paths and actual persistence behavior; cover user-details lookup. | List/update/delete never cross owners, missing/not-owned responses agree, persisted fields match responses; report class coverage, not a new arbitrary percentage goal. | M; preserve existing controller/full-chain tests. |
| T11 | R11, R13, R29 | Add an actual selected-PostgreSQL migration/persistence test job and timestamp reproduction, without replacing fast H2 tests. | Clean and upgrade migrations, unique/FK behavior, save/update timestamps and rolled-back transactions; record whether R29 reproduces. | M; T10. Provision test dependencies only in a later approved implementation. |
| T12 | R06, R08 | Verify wrapper checksum/action/runtime provenance and add image/SBOM scanning for the candidate artifacts. | Wrong integrity input fails; scans reference the immutable image/commit; approved actions and lifecycle scripts are explicit. | M; T07–T09; no claim that mutable tags provide reproducibility. |

T04 is an inexpensive early correction worth doing alongside P0 work; its register classification remains a public-launch blocker rather than an invented requirement to prevent any private Dev verification. No currently passing formatting repair or JWT fallback rewrite is needed.

## Accept Development only after operational evidence exists

These tasks implement or verify the already proposed boundaries after G0 approval. Keep cloud changes in reviewed infrastructure PRs and application changes in separate PRs; do not turn local Compose into a cloud configuration by selecting `local`.

| Task | Register | Small implementation/evidence unit | Required acceptance test | Complexity / dependency |
| --- | --- | --- | --- | --- |
| T13 | R25, R14, R27 | [Single-instance provider protection](architecture/T13_IMPLEMENTATION.md) implemented locally, pending owner review. | Synthetic concurrency, cache, cooldown, transport and isolation checks. No live-provider load test. | Confirm allocation and restart procedure. T14 remains a live-use gate. |
| T14 | R25, R12, R18, R26 | [Provider readiness](architecture/T14_IMPLEMENTATION.md) and [VA application preparation](architecture/VA_API_PRODUCTION_READINESS.md) implemented locally. | Verify owned contact, authorized allocation, restart hold, deployed privacy and credentials. Resolve browser test uncertainty in CI. | Owner review pending. Live-provider G2 gate remains open. |
| T15 | R11 | Define migration-role versus runtime-role grants and a pre-deploy migration entry point. Preserve Flyway enabled/clean disabled and Hibernate validate. | Restricted DML runtime starts on migrated PostgreSQL, cannot perform DDL; reviewed migration role upgrades; pending/invalid schema fails safely. | M; T11. Test the chosen Flyway privilege model rather than assuming it works. |
| T16 | R10 | Review account-scoped IaC and deployment identity before apply: network/host boundaries plus a separately scoped GitHub OIDC role and approved remote-command path. | Plan/account/role review, repository/ref/environment trust conditions, unauthorized role/artifact/secret access denied. No static AWS CI keys. | L; G0. Split network/host and identity PRs; separately approve any provisioning. |
| T17 | R10, R04, R02 | Configure and prove the selected TLS ingress/shared-origin/exact-peer contract using hardened `aws-dev`. | Real HTTPS browser login/save/logout, wrong/missing CSRF forbidden, cookies Secure/HttpOnly as appropriate, HSTS host-only, direct backend and forged XFF/proto denied. | M; T16 plus tested T08/T09. API CSRF cookie must remain browser-readable. |
| T18 | R10, R01, R03 | Deliver separate environment secrets at runtime and prove DB encryption/identity, rotation/non-use of the old key and log/image secrecy. | Missing/wrong secret fails with redacted error; wrong CA/hostname/plaintext DB connection rejected; rotate secret without value leakage; cross-environment JWT rejected. | M; T15–T17. Do not disable validation to get first boot. |
| T19 | R11 | Execute encrypted off-host backup/restore and missing-volume protections with an assigned owner/RPO/RTO. | Restore into an isolated empty database and compare synthetic rows/Flyway history; no empty replacement DB on missing mount; retained backup access/expiry verified. Require the [isolated restore and JWT rejection gate](architecture/T19_IMPLEMENTATION.md#mandatory-session-isolation-and-cutover-gate) before cutover. | M; T15/T18. A snapshot or backup exit code alone is insufficient. |
| T20 | R12, R18 | Implement bounded redacted logs, basic host/disk/backup/certificate/provider signals and actionable owner alerts. | Deliberate stub outage/backup failure/log growth produces correct signals without recording email/ZIP/free text or restarting for provider outages. | M; choose minimal paid metric/log set, document retention. |
| T21 | R08, R27, R28 | Measure candidate-host capacity, readiness and graceful shutdown with synthetic data/owned upstream stubs. | SSR/JVM/DB/backup coexist within CPU/RAM/disk budgets; slow provider, restart and disk pressure behave predictably; no unbounded log growth. | M; T08/T09/T13/T19/T20. Elevate R27/R28 if measurements fail. |
| T22 | R07, R10, R11 | Rehearse deployment of verified immutable images, migration sequencing and compatible rollback on Development. | Same commit/artifacts reach Dev; failed health stops promotion; old image runs after compatible schema change; incompatible change invokes reviewed recovery. Require [fresh keys and old-session rejection](architecture/T22_IMPLEMENTATION.md#mandatory-rollback-session-gate) before reopening traffic. | M; T05–T21. Database rollback is not assumed automatic. |

**G2 sign-off records actual evidence:** account/profile identity; immutable image digests; HTTPS and spoofing probes; secret/DB TLS tests; browser critical flow; restore and rollback timing; resource headroom; provider readiness/quota; named monitoring/cost owner. Existing architecture checklists are useful but checking a document is not execution evidence. A stopped/scheduled Dev instance must have a verified pre-stop backup and a clear tester availability notice.

## Before public launch: authentication, privacy and data integrity

| Task | Register | Small implementation/evidence unit | Required acceptance test | Complexity / dependency |
| --- | --- | --- | --- | --- |
| R14 follow-up | R14 | [Application admission](architecture/R14_IMPLEMENTATION.md) implemented locally, pending owner review. Production remains blocked. | Verify deployed peer attribution, spoof resistance, edge limits, shared-network capacity and restart holds. Verify [proof-first registration](architecture/T26_T27_IMPLEMENTATION.md) and timing with the approved transport. | Single serving backend only. Preserve T13 and T14 gates. |
| T23 | R15 | Separate 401 expiry from 403 permission/CSRF failures in the API/session callback. | Valid-session 403 keeps session; expired 401 ends it; stale responses cannot log out a later session; CSRF bootstrap failure remains fail-closed. | S–M; preserve H1. |
| T24 | R15 | Make logout an awaited coordinated transition with pending/error/retry feedback. | Failed/slow logout never claims confirmed cookie termination; rapid logout/login cannot clear the new cookie; sensitive UI cleanup/reload reconciliation agree. | M; T23; no unrelated auth rewrite. |
| T25 | R16, R40 | Make bootstrap/cache optional, exception-safe and runtime-validated; remove unnecessary persisted identity/ZIP. | Storage denied/corrupt/profile mismatch cases settle loading safely; branch rendering cannot crash; /me remains authoritative. | M; agree minimum retained state. |
| T26 | R16, R17 | [T26 local implementation](architecture/T26_T27_IMPLEMENTATION.md) reports remaining expiry and coordinates the deadline with tab and session checks. Pending owner review. | Cookie-only restoration expires correctly; cross-tab logout/switch and stale fetches cannot expose prior-user state. | M; T24/T25. |
| T27 | R17, R14 | [T27 local implementation](architecture/T26_T27_IMPLEMENTATION.md) covers durable revocation, proof-first registration and reset. Production requires approved email delivery, beta transition and key rotation rehearsal. | Disable/reset/recovery/rotation and copied-token behavior match the documented policy; independent keys and any required issuer/audience checks reject cross-environment tokens. | L; policy decision first, split lifecycle, recovery and email proof. Do not imply veteran verification. |
| T28 | R18 | Remove sensitive search/account log fields, sanitize upstream diagnostics and prevent generated credential/entity strings from exposing secrets. | Logger/string tests show no password/hash/token/email/ZIP/search text; correlation/operational errors remain useful; retention reviewed. | S–M; T20 shares the redaction contract. |
| T29 | R19 | Publish a working verified privacy-request channel and retention/backup handling policy with an owner. | A real synthetic request can be received/verified/resolved; policy matches implementation; sensitive-notes guidance is visible. | S–M; product/privacy approval first. |
| T30 | R19 | Implement minimal agreed account export/correction/deletion operations or a secure documented operator workflow with authorization and audit. | Other users cannot request/receive changes; related rows and backups follow the agreed retention policy; restore does not silently resurrect erased data into active service. | M; T29; avoid extra identity collection. |
| T31 | R20 | [T31 local implementation](architecture/T31_T33_IMPLEMENTATION.md) covers UTF-8, schema, body and query bounds. Retain URL checks. Verify legacy credentials and ingress. | 72/73-byte and multibyte boundaries, long names/email/notes/fields and unsafe URLs return safe field errors, never raw encoder/database exceptions. | M; synchronize existing frontend feedback. |
| T32 | R21 | [T32 local implementation](architecture/T31_T33_IMPLEMENTATION.md) adds canonical identity and Flyway V3. Owner preflight and target-locale rehearsal pending. | Case/whitespace duplicates cannot create distinct identities; login/limiter/save agree; migration safely reports existing collisions. | M; do not blindly lowercase existing data without analysis. |
| T33 | R21, R40 | [T33 local implementation](architecture/T31_T33_IMPLEMENTATION.md) handles field errors and named uniqueness races. Owner review and hosted CI pending. | Parallel duplicate register/save produces deliberate response; malformed JSON/UUID/enum and integrity failure do not leak internals; frontend retains useful field details. | M; T11/T31/T32; keep public API shapes stable or explicitly migrate. |
| T34 | R22 | Verify provider identity or mark user-entered snapshots; use source+external ID for saved status. | Forged source snapshots are rejected or honestly labelled; source-ID collisions do not show wrong saved state; owner checks remain. | M; product/API contract first. |
| T35 | R22, R23 | Align facility category/capability copy and sandbox/live labels with actual provider evidence. | Unsupported/unknown types never promise unverified services; empty/partial/sandbox displays are clear; provider fixture mapping reviewed. | M; no invented capability inference. |
| T36 | R23 | Add explicit source/fetch/verification/stale semantics and an owned correction path. | Changed/retired/unavailable records show truthful freshness and can be reported; bookmark time is not presented as verification time. | M; T34/T35, migrations reviewed through T15. |
| T37 | R24 | Model unknown distance distinctly and expose bounded pagination/partial-result metadata. | Multiple pages, null distances and partial no-match cases display/sort honestly; request bounds respect T13. | M; backend/frontend contract together, no unlimited fan-out. |
| T38 | R26 | T13/T14 cover local failure, coordinate, name, type and distance checks. Confirm representative authorized payloads and remaining contract gaps. | Null entries, absent required fields, NaN/Infinity/out-of-range coordinates and valid empty payloads behave deliberately with safe errors. | S–M; fixture tests, no live malformed calls. |
| T39 | R29 | Use T11's current persistence reproduction to resolve timestamp/null/UTC semantics only where confirmed. | Response timestamps agree with committed values across actual PostgreSQL and timezone boundaries; old-row interpretation/backfill reviewed. | M; do not fix a historical probe by assumption. |
| T40 | R30 | Add an explicit optimistic notes-conflict contract. | Two-tab stale write yields recoverable conflict, including delete/update; no silent overwrite or ownership regression. | M; T11/T39; UI draft integration T43. |
| T41 | R32, R33 | Bind displayed results to successful parameters and cancel/ignore obsolete search requests; canonicalize URL/form filters. | A-success/B-failure, reverse completion, account switch, malformed query/radius and back/refresh/share never mislabel results. | M; may split race fix and URL normalization into separate PRs. R32 is the launch gate. |
| T42 | R34 | Add honest mutation/dashboard error states and recover category filters after deletion. | Failed saves/removes show retry; dashboard failure is not zero results; removing last selected-category row still exposes remaining rows. | M; no service architecture rewrite. |
| T43 | R35, R30 | Coordinate notes dirty/pending/reopen lifecycle and conflict feedback; clarify plain-text help. | Pending Escape/backdrop/cancel and close/reopen cannot lose or replace the wrong draft; failed/stale/conflicting writes are recoverable. | M; T40 and modal work T44. |
| T44 | R36 | Implement a labeled, keyboard-contained notes dialog with background/trigger focus management. | Tab/Shift-Tab stay within open dialog; background inert; editor named; close restores focus; pending/draft policy preserved. | M; native dialog is an option, not a new dependency mandate. |
| T45 | R37 | Correct confirmed text/placeholder contrast using existing design tokens. | Computed contrast on actual backgrounds meets applicable thresholds for footer/input/editor states; no reliance on lint for AA proof. | S; measured token change, no unrelated redesign. |
| T46 | R38 | Remove nested interactive elements, provide one main/skip target and associate labels/hints/errors/invalid state. | DOM and keyboard checks plus form name/description/error focus; unique IDs and server-field feedback verified. | M; split navigation/landmark and field primitive PRs if helpful. |
| T47 | R39 | Add deliberate accessible loading/results/selection/action semantics and reduced-motion handling; verify responsive edge cases. | Keyboard/screen-reader announcements, expanded/current/pressed states, long text, target size, 320px and 200–400% zoom, representative mobile checks. | M; fix measured device defects, do not disable zoom. |
| T48 | R28 | Bound saved storage/list access and add only the required summary/projection/pagination contract. | Per-user save quota, large synthetic list byte/query budgets, stable paging and dashboard summary match; source-ID projection accurate. | M; indexes justified by plans, not speculative caching. |
| T49 | R13 | Commit focused browser end-to-end critical/security flows plus automated accessibility smoke tests; retain manual AT evidence. | Login/search/save/notes/logout; expired session, 403, duplicate, upstream failure; keyboard modal/forms; genuine HTTPS ingress acceptance. | M; build incrementally alongside T23–T48, not one final giant test PR. |

**G3 sign-off:** verify every Production-Yes register row individually. R29 must be reproduced/closed or explicitly resolved with evidence; R05 needs current advisories and actual artifact scans; source fixes alone cannot satisfy R10/R11. Execute a Production account/profile/secrets/certificate/DB/restore rehearsal with synthetic data, approve immutable-image promotion and rollback, and review privacy/resource claims. Do not promote Development database contents or reuse JWT keys. All provisioning and launch actions need separate explicit authorization.

## Deferred or requirement-dependent improvements

These are not unconditional Development/public-launch blockers in the register. They remain visible so cleanup does not masquerade as a security emergency. Reprioritize if measurements or an agreed requirement change their impact.

| Task | Register | Bounded work | Verification / decision | Complexity |
| --- | --- | --- | --- | --- |
| T50 | R27, R44 | Measure network transaction scope/overall deadline and repeated JWT parsing; shorten critical scope where useful. | Slow owned provider fixtures, connection occupancy and bounded latency; preserve quota and token checks. Do not add retries/caches without evidence. | M |
| T51 | R31 | Align domain CHECK/null/import invariants and null-safe reads after legacy-data review. | Actual PostgreSQL migration/backfill/direct-import tests; account-deletion behavior agreed; no invented cascade policy. | M |
| T52 | R40, R41 | Tighten runtime API/header/form typing and extract dashboard/filter concerns in focused changes. | Malformed payloads/Headers inputs, compile-time form key/value constraints, unchanged flows and measured network/render budgets; scoped safe error recovery. | M per slice |
| T53 | R42, R43 | Decide branding/consent evidence needs, then add route titles, safe internal return links and draft-preserving policy navigation. | Product approval, no arbitrary redirects, truthful consent policy and settled-auth navigation; no new personal-data collection by default. | S–M |
| T54 | R44, R48 | Remove confirmed unused code/redundant build setup; clarify check/fix commands and clean-checkout docs/examples. | Symbol consumers rechecked, documented commands work, frozen tooling reproducible, safe examples tracked only by explicit approval. | S per slice |
| T55 | R46 | Verify management endpoint inventory and stale-JWT health semantics at the chosen ingress. | Cookie-free/stale-token probes and ordinary-user management denial; keep management private, do not broaden auth bypasses to simplify probes. | S |

## Completion discipline

- Update the single canonical register with the PR/commit, exact changed source and test/deployment evidence. Historical IDs stay aliases; do not create duplicate projects for them.
- Keep the 70% JaCoCo gate and add meaningful boundary tests; aggregate coverage is not a replacement for persistence/ownership/real-ingress proof.
- For frontend changes run relevant tests, lint/format checks, TypeScript and production build. For backend changes run relevant tests and Maven verify on Java 21. Re-run container/ingress or PostgreSQL tests only where the change affects those boundaries.
- Track an owner, next evidence needed and review date for Needs Verification items. An unknown becomes neither Fixed nor a demonstrated exploit merely because a release date approaches.
- Approve documented residual risk only with scope, compensating control, owner and expiry. Cost pressure is not a compensating control. Leave architecture/account/production decisions to explicit review.

The two documents are currently subject to the repository's existing ignored `/docs` policy. This planning task does not change that policy, commit or push files, or perform any remediation.

## 2026-12-29 — T19 / R11 progress

[Isolated recovery evidence and runbook](architecture/T19_IMPLEMENTATION.md)
cover local encrypted dump/restore, T15 ownership, authenticated persistence
and empty-storage refusal. T19 remains open for approved owners and recovery
targets, T18 transport, encrypted off-host access/expiry evidence and a timed
host replacement, storage identity and rollback drill. No AWS acceptance
or G2 sign-off is implied.

## 2026-12-29 — T18 local evidence and T22 handoff

[T18 local verification](architecture/T18_IMPLEMENTATION.md) covers deployed-profile
JDBC, packaged migration, encrypted backup and recovery over verified TLS,
file mounts, credential rotation and independent JWT keys. T18 stays open for
host permissions, AWS identity and secret delivery, certificate operations,
legacy key retirement and actual log/image checks. Carry the storage, backup,
migration, credential withdrawal, startup and rollback sequence into T22.
No deployed acceptance or production approval is implied.

## 2026-12-30 — T22 local progress

[Runbook and results](architecture/T22_IMPLEMENTATION.md) record the local
legacy transition and private full-stack rehearsal. T22 remains open for
an owner-approved Development rehearsal with verified release provenance,
host and volume identity, off-host recovery, real prior-image rollback and
traffic approval. No deployment or automatic promotion was performed.
