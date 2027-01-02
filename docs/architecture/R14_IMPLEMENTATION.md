# R14 — Application-wide abuse prevention

2027-01-01 · Baseline `main` at `1418795` · **Partially Fixed** · High · Production blocker. Local single-instance implementation pending owner review.

## Assessment

Spring Security already enforced CSRF, JWT authentication and server-side ownership. Tomcat already restricted forwarding trust to explicit peers. [T13](T13_IMPLEMENTATION.md) covers provider misses, quotas, concurrency, coalescing, caching and cooldowns. Those gates remain in place. [T14](T14_IMPLEMENTATION.md) still governs live use.

The previous authentication map grew with endpoint, address and email combinations. Changing either identity gave another allowance. DTO validation ran before admission. Other API traffic, including local searches, cache hits, saved lists, writes and notes, could still consume CPU or database work without a comparable budget. Local 429s lacked retry guidance.

The [OWASP Authentication Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html) informed account throttling, generic failures, timing and denial-of-service trade-offs. Known and unknown bad logins return the same 401 and use the same budgets. Duplicate registration now performs password hashing and returns generic text without an email. **Registration remains distinguishable** through 201 with automatic sign-in versus 409 without a session. Hashing reduces one timing difference and does not establish timing equality. The owner must address this residual disclosure before public acceptance. Changing the sign-in contract requires a separate authentication decision.

## Request path and proposed defaults

[SecurityConfig](../../backend/src/main/java/com/veteransconnect/config/SecurityConfig.java) installs [AdmissionFilter](../../backend/src/main/java/com/veteransconnect/security/AdmissionFilter.java) twice. The first stage runs before CSRF and JWT processing. Health and session requests have separate pools so ordinary API saturation alone does not prevent probes or logout. The second stage follows authorization and precedes MVC binding, validation and service calls. Denied requests never skip authorization to reach a controller.

Each row has a rolling 60-second window. Configure Spring properties under `security.admission.<group>.` with the column names below. A dash means the dimension does not apply. The last column caps simultaneous work separately for each client and each applicable account.

| Group | Traffic | total | client | account | concurrent | per-identity |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| api | Everything except health and session | 3600 | 240 | — | 48 | 12 |
| health | Private Actuator health probe | 240 | 120 | — | 4 | 2 |
| session | CSRF bootstrap and logout | 600 | 90 | — | 8 | 4 |
| auth | Login and registration combined, including invalid bodies | 120 | 12 | — | 4 | 2 |
| search | Resource searches including hits and invalid parameters | 300 | 60 | 20 | 12 | 2 |
| read | Remaining GET, HEAD and OPTIONS including /me, users and saved lists | 1800 | 180 | 90 | 32 | 8 |
| write | Remaining methods including save, delete and notes updates | 600 | 90 | 40 | 12 | 4 |

Reads allow page fan-out. Writes share a smaller database budget. Search limits cover local work while allowing more hits than the T13 miss budget. Authentication has the smallest worker budget for BCrypt. Verified account names come from the stored Spring principal, preserving distinct stored names. Request parameters, paths and submitted resource owners cannot choose that key.

[AuthRateLimiter](../../backend/src/main/java/com/veteransconnect/security/AuthRateLimiter.java) counts valid submissions before lookup, including successes, separately for login and registration. Both share these settings from [application.properties](../../backend/src/main/resources/application.properties) but have independent histories.

| Environment variable | Default | Purpose |
| --- | ---: | --- |
| AUTH_RATE_LIMIT_WINDOW_MS | 900000 | Rolling 15 minutes |
| AUTH_RATE_LIMIT_MAX_ATTEMPTS | 10 | Per stripped, lowercased submitted email across clients |
| AUTH_RATE_LIMIT_LOGIN_CLIENT | 30 | Limit attempts across addresses while allowing shared networks |
| AUTH_RATE_LIMIT_REGISTER_CLIENT | 12 | Lower expected account creation volume |
| AUTH_RATE_LIMIT_TOTAL | 1200 | Per operation across all emails and clients |

These are initial engineering budgets. Measure with synthetic shared-network, normal navigation and burst traffic before acceptance. A targeted campaign can temporarily exhaust an account or shared client. Rejections do not extend the rejecting window or set a persistent lock. Earlier gates still charge admitted work. API and provider gates can independently reject requests.

## State, responses and privacy

[AdmissionWindow](../../backend/src/main/java/com/veteransconnect/security/AdmissionWindow.java) samples monotonic time, prunes expired entries, checks all dimensions and reserves capacity under one lock per group. It holds no lock during downstream work. Only admissions occupy history, at most one record per accepted request and two identity counts per distinct pair. New keys cannot evict live history. The nine windows retain at most 9,660 attempts at defaults. Expired entries are removed on the next admission check in that group and may remain in idle memory. Active counts survive expiry and release in a finally block for the synchronous chain. No waiting queue is added. Reassess leases before adding async controllers.

Invalid settings fail startup. Totals must be 1–50,000 per window, identity budgets 1 through the total, concurrency 1–256, per-identity concurrency 1 through that cap and authentication duration 1–86,400,000 ms. Protect heap dumps because working state includes names and addresses.

All local admission 429s return the same JSON message and status. Retry-After is a conservative whole window rounded up to seconds, one second for busy workers or 60 seconds for existing T13 local rejections. Clients should back off. Upstream failures and provider cooldowns retain T13 semantics. Micrometer counter `nextsitrep.admission` uses only fixed operation and result labels (admitted or rejected). Each gate counts independently. Keep metrics private and disable request dumps, raw query, header, body and credential logging. Verify redaction across ingress and monitoring separately.

## Required deployment evidence

1. Follow [H2-B](../../backend/HTTPS_SECURITY.md). Block direct origin access and restrict health to internal probes. Verify the Cloudflare tunnel and authenticated path to the controlled ingress. Accept Cloudflare client metadata only from that verified chain. Strip incoming forwarding values, overwrite X-Forwarded-For with one canonical viewer address and set X-Forwarded-Proto from verified transport. Reject ambiguous metadata. Pin only exact immediate proxy addresses in TRUSTED_PROXY_IPS. Keep AUTH_RATE_LIMIT_TRUST_FORWARDED_HEADERS false and framework forwarding disabled. Tomcat normalizes the peer. The application reads only getRemoteAddr.
2. Verify the actual /api route. The Next rewrite can collapse viewers into one shared peer. Prefer controlled ingress directly to Spring for API traffic. With synthetic clients, show that forged Forwarded, X-Forwarded-For and CF-Connecting-IP cannot rotate allowances or alter HTTPS, two viewers remain independent, direct origin access fails and legitimate shared networks remain usable. Verify edge flood, body size, connection, timeout and preflight controls. Servlet admission cannot protect work before its filters.
3. Run exactly one serving backend. Close public traffic before replacement, drain requests, stop the old process and record the stop time. Hold traffic for at least the longest window (15 minutes by default) after confirmed stop and respect any longer [T13 restart hold](T13_IMPLEMENTATION.md). Keep traffic closed if timing or cooldown is unknown. Verify automatic crash recovery cannot reopen traffic early. Rehearse with stubs before enabling live use. Apply the same hold on rollback and verify equivalent protection before reopening. No database migration is involved.
4. Do not overlap replicas or rolling replacements. Before scaling, coordinate atomic account, client, process-wide and provider quotas, in-flight capacity, pacing and cooldowns across instances. Verify failure behavior and restart recovery. No infrastructure change is part of this implementation.

## Local verification

Java 21, Maven Wrapper offline, synthetic users and controlled providers. Commands ran in backend and exited 0.

- `./mvnw -o -B -ntp -Dtest=AdmissionWindowTest,AdmissionSecurityTest,UserServiceTest,ProviderGateTest test` passed 32 tests. [Window tests](../../backend/src/test/java/com/veteransconnect/security/AdmissionWindowTest.java) cover 64 concurrent contenders, exact expiry, identity churn, saturation, active work, failure cleanup, configuration and aggregate counter labels. [Security tests](../../backend/src/test/java/com/veteransconnect/security/AdmissionSecurityTest.java) cover known and unknown logins, duplicate registration, spoofed metadata, malformed requests, isolation, saved mutations and uniform 429 responses.
- `./mvnw -o -B -ntp clean verify` ran once. All 386 tests passed with zero failures, errors or skips, including 8 trusted-proxy integration, 24 saved-resource security and 24 provider client tests. JaCoCo measured 1,171/1,257 lines (93.16%, minimum 70%) and 644/786 branches (81.93%). Existing H2/Flyway compatibility, Hibernate dialect and explicit authentication provider warnings remain.
- `git diff --check` passed. No frontend changes or frontend run. Hosted CI, separate PostgreSQL verification, deployed ingress and restart exercises remain outstanding. No live provider or production load tests were performed.
