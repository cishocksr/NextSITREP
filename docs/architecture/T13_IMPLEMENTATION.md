# T13 — External provider request protection

2026-12-31 · Local implementation on `security/t13-provider-rate-limiting` from `69d39c5`. Pending owner review. No live integration or deployment approval.

## Problem and policy

A search could issue one geocode and up to three sequential VA queries. Existing HTTP timeouts, ZIP normalization, type deduplication and authentication throttling left aggregate provider traffic unconstrained. The geocoder's concurrent map had no expiry or capacity bound and simultaneous misses could duplicate work. Missing VA data could become a successful empty search.

Policy checked on 2026-12-31 using documentation only.

- [VA working with APIs](https://developer.va.gov/about/working-with-va-apis) describes 60 requests per minute per consumer and IP limits for unauthenticated calls. The reset header measures seconds remaining. The local default reserves 15 requests per minute of headroom. Confirm actual access, environment, allocation and competing consumers with VA before enabling traffic.
- [Public Nominatim policy](https://operations.osmfoundation.org/policies/nominatim/) caps aggregate traffic at one request per second, requires identifying headers and attribution, and limits acceptable use. Keep requests user-triggered, moderate and cached. No autocomplete, bulk jobs, personal information or public load tests. Confirm contact ownership, visible OpenStreetMap attribution, licensing and provider suitability under T14. Only a normalized US postal code and fixed search options go to the geocoder.

## Configuration

Spring properties are read at startup. Existing endpoint, identification and timeout settings remain in [application.properties](../../backend/src/main/resources/application.properties#L47). New limits default in [VaFacilitiesClient](../../backend/src/main/java/com/veteransconnect/client/VaFacilitiesClient.java#L38). Use Spring property overrides, for example `--va.api.requests-per-minute=30`. Keep credentials in the existing secret-delivery path.

| Property | Default | Meaning |
| --- | --- | --- |
| `va.api.requests-per-minute` | 45 | Rolling 60 seconds, allowed 2–60. Reduce for the approved share. |
| `va.api.account-requests-per-minute` | 9 | Positive and strictly below the aggregate. Lower both together if necessary. |
| `va.api.max-concurrent` | 4 | 1–16 active distinct VA calls. Each account can lead one. |
| `va.api.base-url`, `va.api.key` | VA sandbox, local placeholder | Supply an authorized key via existing configuration. Deployed startup checks and client placeholder rejection remain. |
| `va.api.connect-timeout-ms`, `va.api.read-timeout-ms` | 2000, 5000 | Each must be 1–30000 ms. |
| `geocoding.nominatim.base-url` | https://nominatim.openstreetmap.org | Override without a code change. Use trusted HTTPS origins for live providers. |
| `geocoding.nominatim.user-agent` | NextSITREP/1.0 with repository URL | Existing `GEOCODING_USER_AGENT` override. Blank values and line breaks rejected. Verify contact separately. |
| `geocoding.nominatim.connect-timeout-ms`, `geocoding.nominatim.read-timeout-ms` | 2000, 3000 | Each must be 1–30000 ms. |
| `geocoding.nominatim.cache-enabled` | true | Keep enabled for public use. Disabling storage leaves pacing and coalescing active. |

## Execution and failure semantics

Each singleton client owns a [ProviderGate](../../backend/src/main/java/com/veteransconnect/client/ProviderGate.java). A short synchronized section checks cache, active requests, cooldown, concurrency and quotas. Network calls and waits occur outside the monitor. Elapsed time uses a monotonic ticker. Wall time is used only to interpret HTTP dates.

- VA charges the leader before dispatch, including failed attempts. A local transport failure can conservatively spend a slot. The bounded attempt deque also limits per-account state. An all-category miss costs up to three. Hits and duplicate followers spend no provider quota. Distinct work has zero queue capacity and fails immediately when busy.
- Nominatim allows one leader and waits at least one second **after completion**, including failure, before another miss can start. This trades throughput for safe spacing. Callers arriving too early receive a local 429.
- Up to 16 duplicate callers per provider can wait at most two seconds each, with a further limit of four per VA account. A follower timeout or interruption releases its slot without cancelling shared work. Interrupted waits restore the interrupt flag. Leaders use bounded HTTP timeouts. Browser disconnects do not guarantee server-side cancellation.
- The [transport](../../backend/src/main/java/com/veteransconnect/client/ProviderTransport.java) uses Spring RestClient with JDK HTTP/1.1 and redirects disabled. The application entry point sets JVM-wide `jdk.httpclient.redirects.retrylimit=1` before Spring starts. Surefire sets it at JVM launch. This suppresses transparent GET replays on the tested JDK. Alternate launchers must set it before HTTP initialization. Recheck on JDK changes and review other JDK clients before adding them. No application retries. Any future retry must re-enter admission.
- VA stores up to 256 immutable result lists for five minutes. Keys use the same typed latitude, longitude, facility type, normalized radius and page size sent on the wire. Signed zero is canonical. The endpoint, route and key are fixed per client. Nominatim stores up to 2,048 coordinate pairs for 24 hours by normalized ZIP, with US, JSON and one result fixed. Both use least-recently-used eviction and expiry from successful insertion. Expiration is checked on access. Stale entries may remain in memory until accessed, evicted or restarted.
- A genuine VA empty array is valid. Missing data, wholly unusable records, bad coordinates and upstream failures never populate a successful entry. No-match geocoding remains a sanitized 400. A failed required call aborts the search. No partial success is substituted.
- Upstream 429, exhausted VA remaining headers (including on success), or 503 with Retry-After start a provider-specific cooldown. Use the longer positive delay from Retry-After (seconds or RFC 1123 date) and VA RateLimit-Reset (seconds). Missing, expired, zero or unusable guidance falls back to 60 seconds when no positive delay exists. Overlapping signals cannot shorten a cooldown. Already admitted work can finish. Fresh cache hits remain available. Provider failure, cooldown and follower timeout return sanitized 503 responses. Local admission uses the existing 429 handler.

## Privacy and boundaries

The account comes from the authenticated principal through [ResourceSearchServiceImpl](../../backend/src/main/java/com/veteransconnect/service/ResourceSearchServiceImpl.java#L60). The gate uses a normalized account name only in bounded in-memory admission state. Old attempt records are pruned on subsequent admissions. No account, keywords, saved flags or notes enter provider cache keys or values. Filtering and current-user saved-ID lookup stay per search. Ownership, authentication, CSRF and persistence rules are unchanged.

Provider diagnostics use fixed provider and event names for attempts, hits, failures, admission rejection and cooldowns. Enable DEBUG only on `com.veteransconnect.client.ProviderGate` for event counting. Keep wire logging, raw URLs, payloads, header capture and high-cardinality tracing disabled. Protect process dumps because cache keys contain location information.

## Operations and audit limits

Run one active process with exclusive traffic control. Restart clears budgets, pacing, cache and cooldowns. These are operator requirements for live searches.

1. Close search traffic before planned restarts or replacements. Drain in-flight requests and confirm the previous process has stopped. Record the stop time as a conservative upper bound on the last completed attempt.
2. Keep searches closed until at least 60 seconds after that stop time and until any longer provider cooldown has expired. If prior usage or cooldown is unknown, keep traffic closed until verified. Confirm a single active backend and exclusive provider usage before reopening.
3. Account for crashes and host reboots before enabling live traffic. Both [local Compose](../../docker-compose.yml#L52) and [AWS Development Compose](../../docker-compose.aws-dev.yml#L39) use `restart: unless-stopped` for the backend. A healthy replacement can serve requests immediately. Require a verified traffic hold that survives automatic restarts, or an owner-approved manual restart procedure with automatic backend restarts disabled. Until one is in place, use controlled stubs only. Rehearse unexpected exit and recovery with stubs and verify zero outbound calls during the hold.
4. Apply the same procedure on rollback. There is no schema migration. Rolling back removes these protections, so keep live searches disabled until equivalent controls exist.

Before adding replicas or other consumers, coordinate quotas, per-account fairness, cooldowns and aggregate geocoder pacing across all callers or use a single controlled dispatcher. Independent per-process defaults cannot enforce a shared limit. No external infrastructure was introduced.

R14 remains partial for authentication and broader ingress controls. R25 has local quota protection, with live authorization, attribution, contact and readiness outstanding. R27 still needs total search deadlines, database occupancy measurements and transaction-scope review. Provider admission does not bound cached search traffic or the entire transaction. Historical findings remain open for their outstanding criteria.

## Verification evidence

Local Temurin 21.0.13.1+2, offline Maven Wrapper, synthetic Spring mock responses, controllable clocks and a loopback-only HTTP stub. No live API calls.

- Focused client, logging, search and gate regressions passed. Initial failures exposed outdated diagnostic assertions and a sandbox socket restriction. Exact log expectations were updated, and the socket test ran with permission. The final full run includes the loopback test and both additional concurrency tests.
- `cd backend && ./mvnw clean verify -B -ntp -o` ran once and exited 0. All 333 tests passed with zero skips. JaCoCo covered 994 of 1,078 lines (92.21%, minimum 70%). ProviderGate covered 115 of 118 lines. The suite includes authentication, saved-resource security and ownership regressions.
- [Gate tests](../../backend/src/test/java/com/veteransconnect/client/ProviderGateTest.java) cover rolling limits, cache bounds, concurrent admission, cancellation, timeouts, pacing, reset headers and invalid settings. [Client tests](../../backend/src/test/java/com/veteransconnect/client/ProviderClientTest.java) cover coalescing, key separation, saved-state isolation, 429 recovery, malformed guidance, dropped connections, redirects and stalled responses. SensitiveLoggingTest checks exact safe event arguments.
- `git diff --check` passed. No frontend changes. Separate PostgreSQL CI rehearsal, hosted CI, live credentials, provider allocation and deployment behavior remain unverified.
