# T31–T33 · Input validation, identity and API errors

2027-01-01 · Baseline `28941c3` · Local implementation for owner review. R20 and R21 remain **Partially Fixed**, with production acceptance outstanding.

## Assessment

Existing DTOs required credentials, registration fields and saved resource keys. The service validated ZIP and radius. Notes already had a 5,000-character limit. T14 had already restricted provider websites and rendered links to absolute HTTP(S) without credentials. Those protections remain. Spring Security still authenticates requests, restricts profile access to self and checks saved resource ownership. [R14](R14_IMPLEMENTATION.md) runs before MVC and [T13](T13_IMPLEMENTATION.md) still gates external work.

The gaps were missing database bounds, unconstrained keyword and transport sizes, JSON coercion, an encoder limit reached after validation, case-sensitive persistence alongside normalized throttling, unmanaged uniqueness races and exception text reaching the browser. The browser discarded field associations. Registration still issues a session for a new user and returns 409 for an existing address. The authentication lifecycle task owns that disclosure.

## T31 · Authoritative inputs

Lengths below count Java and JavaScript UTF-16 units unless stated otherwise. They conservatively fit PostgreSQL character limits. Optional saved fields may be null. Required text must be nonblank. No punctuation or script allowlist applies to personal names.

| Input | Accepted contract |
| --- | --- |
| Login and registration | Valid email up to 255 after canonicalization. Nonblank password up to 72 UTF-8 bytes. Registration alone retains the minimum of 8 UTF-16 units. |
| Registration profile | First and last names up to 255 each, supported branch enum, five ASCII ZIP digits. |
| Self lookup | UUID path or one email, branch or five-digit ZIP filter. Repeated or competing filters fail. An email match returns the current object. Branch and ZIP return zero or one item. No filter returns an empty list. |
| Search | Five-digit ZIP, optional category enum, optional nonblank keyword up to 100 without control characters, optional decimal integer 1–100 miles. No repeated search controls. Existing browser default 25 and service default 50 remain. |
| Save | External ID and name up to 255, source VA_FACILITIES, supported category. Description up to 10,000, phone 20, website and address 255 each, city 100, state two uppercase letters, ZIP five digits or ZIP+4. Website still requires HTTP(S). |
| Notes | Up to 5,000 on save and patch. Blank or null patch clears notes. Treat text as private. |
| Transport | Raw query up to 2,048 UTF-8 bytes after ingress admission. JSON record bodies up to 65,536 bytes after operation admission. The application reads at most one excess byte even without Content-Length. |

[RequestBodyLimits](../../backend/src/main/java/com/veteransconnect/validation/RequestBodyLimits.java) checks the flat JSON object before binding, including duplicate keys, trailing content, enum names, non-string types, NUL and malformed surrogate pairs in known fields. Revisit this check before adding numeric or nested request records. Size limits are code constants. They cover MVC JSON inputs and the raw query, not arbitrary traffic before Spring. Configure consistent upstream request and connection limits and verify ingress-generated rejections separately.

[BcryptPassword](../../backend/src/main/java/com/veteransconnect/validation/BcryptPassword.java) validates the original string. The application never trims, normalizes or truncates a password. Tests exercise the packaged BCrypt encoder at 72 bytes and confirm rejection at 73. Short existing passwords remain eligible for login. Hashes cannot reveal the original length or prove historical encoder behavior. Confirm prior deployment versions before rollout. If an older encoder truncated inputs, require an owner-approved recovery plan for affected users. Do not implement fallback truncation.

## T32 · Identity and migration

[EmailIdentity](../../backend/src/main/java/com/veteransconnect/validation/EmailIdentity.java) strips surrounding Java whitespace and lowercases the full address with Locale.ROOT. No dot removal, plus-tag rewriting, provider rules or Unicode composition. Registration and login construct canonical DTOs before validation. Throttling, user details, profile and resource service lookups use the same policy. Repository queries retain exact indexed comparisons against canonical values. Tokens use the stored principal. A previously mixed-case JWT subject can require fresh login after migration.

[Flyway V3](../../backend/src/main/java/db/migration/V3__canonical_email.java) locks PostgreSQL users against writers in the migration transaction. It compares Java canonical values with database lower(trim(email)), counts matching keys and stops before updates on collision, incompatible folding, whitespace or length. It rewrites only email values, retains the existing unique constraint and adds a canonical-form check. UUIDs, password hashes and ownership references remain unchanged. The checksum covers SQL and a versioned Java policy identifier. Keep V3 immutable. The database collation must be rehearsed on the target version, especially for international addresses.

### Owner-operated release procedure

1. Verify the separate target, current backup, restore rehearsal, prior credential policy and deployed database locale. Rehearse V3 against an authorized isolated copy before release. No deployed records were accessed here.
2. Close traffic and drain writers. Observe R14 and T13 restart holds. Count collision groups privately without printing identities using the query below. A zero count still requires the full Java preflight.
3. Run the existing packaged migration job with the migration role. On any collision or incompatibility, keep traffic closed and stop for owner review. Do not merge, delete, reassign, manufacture aliases or repair Flyway history. Resolve ownership only through a separately approved process. Confirm the failed V3 left no partial change.
4. Verify schema history, row counts, UUID ownership, login and saved records with authorized synthetic probes before reopening. A committed case rewrite loses original spelling. An older application can also fail schema validation or submit noncanonical values. Roll back through an approved pre-upgrade restore with writers stopped, or use an approved forward correction. Account for intervening writes before any restore.

```sql
SELECT count(*) AS collision_groups
FROM (SELECT 1 FROM users GROUP BY lower(trim(email)) HAVING count(*) > 1) groups_found;
```

## T33 · Safe errors

The public JSON contract has numeric status and a safe message. Validation can also include an errors object keyed by server-defined fields. Timestamps are optional. The browser maps recognized names to local guidance, retains form values and associates errors with controls. It ignores arbitrary upstream messages and unexpected keys. Existing success decoders and session transitions remain in place.

- 400 covers malformed bodies, UUIDs, filters and field failures. 413 and 414 cover excess body and query sizes.
- 401 covers failed login and missing or expired authentication. 403 covers forbidden actions and CSRF. A missing or foreign saved resource receives the same 404.
- 409 covers duplicate registration and saved resources. Both writes flush within the transaction. Only SQLSTATE 23505 on the two known unique constraints receives that mapping. Other integrity failures receive generic 500 responses.
- 429 preserves the R14 JSON and Retry-After header. Provider unavailability remains 503. Unexpected failures receive a generic response.
- Saved request string representations are redacted. Hibernate JDBC error detail can contain rejected values, so application logging suppresses those two detail categories and counts integrity failures through the fixed Micrometer counter nextsitrep.persistence.integrity. Keep bind logging, request dumps and raw query logging disabled. Separately verify database, edge and monitoring redaction before release.

## Local verification

Synthetic inputs and disposable databases only. The following checks exited 0.

- Focused Maven tests covered 71 existing controller, service and security cases, then 29 admission, provider and boundary cases. The final six boundary cases included a separate check that unrecognized integrity failures stay generic. Counts overlap.
- `bash scripts/ci/test-postgresql.sh` passed four migration and four runtime tests on PostgreSQL 15. Rechecked after versioning the V3 checksum. Collision rollback preserved both identities. Separate HTTP clients racing registration and save each received one 201 and one sanitized 409. Mixed-case registration and login, restart, least privilege, rollback and ownership passed.
- Java 21 `./mvnw -o -B -ntp clean verify` ran once. All 395 tests passed, zero failures, errors or skips. JaCoCo covered 1,253/1,353 lines (92.61%, minimum 70%) and 724/898 branches (80.62%). Existing H2/Flyway, dialect and explicit authentication provider warnings remain. An incremental coverage warning after editing V3 cleared on clean verification.
- Focused Vitest passed 72 tests. Full `bun run test:run` passed 179 tests across 14 files. `bun run lint:check`, `bun run format:check`, `bun run build` and `bun run type-check` passed. `bun run test:security:http` passed all four checks.
- `bun run test:browser` passed all three production browser checks. The first run expected raw mock login text and stopped before saving. The next run selected the save alert title. The final browser-only run verifies the exact safe login and save messages, absence of raw fixture errors, retry, notes, logout, recovery, accessibility and reflow. No timeout or interaction bypass was added. Biome checked the updated browser file.
- `python3 scripts/ci/test-recovery.py` passed the packaged JAR migration and recovery drill with disposable PostgreSQL 15.18. It compared users, saved rows, all three history entries, constraints, indexes, owners and authenticated reads after restore. Temporary artifacts were removed.
- `git diff --check` passed. Hosted CI and deployment evidence remain outstanding. No deployed database, live provider, cloud setting or security exception was changed.
