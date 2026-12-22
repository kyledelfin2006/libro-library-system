# Agent and Contributor Guide

This file is the repository's internal entry point for AI agents and human contributors. Read it before changing code or documentation. The README is the recruiter-facing project overview; it is not the authority for implementation details.

## Start here

1. Read this file for contributor rules and the source-of-truth map.
2. Read [Current System Engineering Reference](docs/reference/engineering-reference.md) for the repository map, current layer contracts, API inventory, configuration, and test strategy.
3. Read the relevant focused document before editing:
   - [Role and JWT guide](docs/reference/security-roles-and-jwt-guide.md) for live role/loan behavior and JWT authentication rules.
   - [Loan implementation guide](docs/guides/loan.md) for the loan lifecycle, API, schema, and build flow.
   - [Web UI guide](docs/guides/web-ui.md) for the `ui/` app: pages, roles, build, tests, and delivery.
   - [Development roadmap](docs/reference/ROADMAP.md) for outstanding work.
   - [API documentation guideline](docs/guides/api-documentation-guideline.md) for controller/OpenAPI documentation.
   - [Domain decisions](docs/guides/domain-decisions.md) for the physical-copy model and loan constraints.
   - [Architecture design rules](docs/architecture.md#design-rules) for the settled layered feature-package structure.

## Sources of truth

Keep facts in the artifact that owns them. If prose disagrees with running code, migrations, or tests, investigate and correct the stale prose instead of treating it as implemented behavior.

| Question | Source of truth |
| --- | --- |
| What an endpoint currently does | Controller mappings, DTOs, service behavior, generated OpenAPI, and API tests |
| What access is currently enforced | SecurityConfig, any method/service authorization checks, and security tests |
| What roles and columns the database accepts | Latest applied Flyway migrations; JPA mappings must match |
| Current entity and relationship model | JPA entities plus [Domain Decisions](docs/guides/domain-decisions.md) |
| API documentation conventions | [API Documentation Guideline](docs/guides/api-documentation-guideline.md) |
| JWT authentication and current role/loan policy | [Role and JWT guide](docs/reference/security-roles-and-jwt-guide.md) and [JWT Authentication Design](docs/reference/jwt-authentication-design.md); verify live behavior against code and tests |
| Remaining work | [Development roadmap](docs/reference/ROADMAP.md) |
| Settled architecture choices | [Architecture design rules](docs/architecture.md#design-rules) |
| Open work and next steps | [Development roadmap](docs/reference/ROADMAP.md) |
| Recruiter-facing project description | [README](README.md) and the public-facing documents it links to |

## Current implementation facts

- The project is a full-stack system: a single-module Java 25 / Spring Boot 4.1 REST API (the backend) plus a React/TypeScript web UI in `ui/`. The API uses Spring MVC, Spring Data JPA, Hibernate, PostgreSQL, Flyway, and Maven.
- Login at POST /app/auth/login authenticates through Spring Security, LibroUserDetailsService, and BCrypt, then issues a 15-minute HS256 JWT. Protected routes accept Bearer tokens only; HTTP Basic is removed.
- POST /app/users/signup, POST /app/auth/login, and GET /livez, GET /readyz are public. Other routes require authentication. The filter chain is stateless and CSRF is disabled for this Authorization-header-only API.
- Login and signup requests pass through a configurable per-IP fixed-window MVC interceptor after Spring Security and before body binding/controller invocation; over-limit requests return 429 without reaching the controller/service. Counters are per process and reset on restart. A separate per-account throttle (`LoginThrottleService`, V10 `login_throttle`, shared in PostgreSQL) refuses a university ID for 15 minutes after 5 failed sign-ins in 15 minutes from any IP (429 `LOGIN_THROTTLED` with `Retry-After`), keyed by the submitted ID whether or not it exists; failed and blocked sign-ins are audited as `LOGIN_FAILED`/`LOGIN_BLOCKED`. `SERVER_FORWARD_HEADERS_STRATEGY` defaults to `none`; use `native` only when the app port is reachable solely from the trusted reverse proxy or load balancer. Use gateway throttling and private app ingress before scaling or public exposure.
- CORS is disabled by default. `LIBRO_CORS_ALLOWED_ORIGINS` accepts comma-separated exact UI origins; wildcard origins are rejected, cookies are disabled, and `Retry-After` is exposed to browser clients.
- JWT issuer/audience default to `libro-api`; `LIBRO_JWT_SECRET_BASE64` is required and must decode to at least 32 bytes; tokens carry a `kid` derived from it, and retired keys in `LIBRO_JWT_PREVIOUS_SECRETS_BASE64` still verify (never sign) during a rotation. Tokens validate signature, issuer, single audience, time claims, subject, and exactly one known role. See [JWT Authentication Design](docs/reference/jwt-authentication-design.md).
- Passwords must satisfy the 8–72 character complexity policy and remain within BCrypt's 72 UTF-8 byte input limit. Signup, password changes, and login enforce the byte boundary. Signup, owner changes, and staff resets also refuse a common word padded with digits/symbols (list in `src/main/resources/security/common-password-words.txt`) or a password containing the account's university ID or email local part (400 `PASSWORD_TOO_WEAK`).
- The live UserRole values are STUDENT, FACULTY, ADMINISTRATOR, and LIBRARIAN.
- STUDENT means a student patron; FACULTY means school faculty using the library as patrons; ADMINISTRATOR means a library assistant (such as fellow faculty, student assistants, or volunteers), not a system administrator; LIBRARIAN means the library's librarian.
- Book reads allow all four roles. Book creation, update, and deletion allow ADMINISTRATOR and LIBRARIAN.
- A Book includes an optional description and a positive `replacementCost`; the public API uses replacement-cost names for search, sort, filtering, and statistics. The old `price` API names are removed.
- Librarians create faculty and administrator/library-assistant accounts. Administrators can list/read/manage student and faculty accounts and delete those accounts, and reset student passwords; only librarians reset faculty passwords, and librarians may also manage/delete/reset administrator accounts. Students and faculty can delete their own accounts. Staff cannot manage another librarian account; administrator and librarian accounts cannot delete themselves.
- User account ownership and target-role rules are enforced in UserService as well as by route authorization. Staff-assisted password reset and librarian-created faculty/assistant accounts set `mustChangePassword`; an owner password change clears it. The flag is returned by login and `GET /app/users/me`; while it is true, `AccountStateFilter` lets the token reach only `GET /app/users/me` and the owner's password route (403 `PASSWORD_CHANGE_REQUIRED`). The same filter rejects (401) a token whose account was deleted, whose role no longer matches, or that was issued before the account's last password change or reset (V9 `password_version`, carried in the token as `pwv`), so the UI signs in again after a password change. Patrons naming another university ID get 403 before the lookup, and public signup reports one generic duplicate message (`ACCOUNT_ALREADY_EXISTS`), so neither reveals which IDs exist. Accounts listed in `LIBRO_DEMO_LOCKED_ACCOUNTS` (public demo accounts) refuse owner profile/password changes and self-deletion (`DEMO_ACCOUNT_LOCKED`), except finishing a required password change.
- `GET /app/users/me` returns the authenticated account's current public profile; a deleted account returns 404. Library staff can list role-scoped loans with `GET /app/loans`, filtering by status, overdue state, and borrower before pagination.
- No librarian account is seeded by migration. An opt-in startup runner can create the first librarian from five environment variables, including a BCrypt hash; the values are all-or-nothing, repeat starts are idempotent, and logs omit account data and the hash. The historical V2 administrator bootstrap remains in place.
- Spring Boot Actuator runs on a private management port (`MANAGEMENT_SERVER_PORT`, default 9091, never published) exposing `health` and `prometheus`. SecurityConfig permits only GET of those paths, and only for requests that arrive on that port (matched by the connection's local port, not a header), so Prometheus can scrape without credentials; the same paths on the public port stay protected. Public liveness and readiness probes are also served on the application port as `/livez` and `/readyz` with hidden details; Docker and Compose probe `/readyz`.
- Every successful response uses the `ApiResponse<T>` envelope (`success`, `message`, `data`, `timestamp`), including login and pages (`ApiResponse<Page<T>>`); errors use `ErrorResponse`, which also carries `requestId`. Filter-chain 401/403 and 429 responses use the same JSON error body.
- `RequestIdFilter` assigns an `X-Request-Id` (a safe inbound value or a UUID) to every request, the log pattern and error bodies. The book list route, `GET /app/books/query`, is the only paginated book list and search endpoint (default size 12, maximum 100); the earlier `/all`, `/search`, `/budget`, `/sorted`, `/replacement-cost`, `/stats/count`, and `/stats/average-replacement-cost` routes were removed because it covers them.
- `docker compose --profile proxy up` adds a Caddy TLS reverse proxy (`infra/caddy/Caddyfile`); metrics `libro.rate_limit.rejections`, `libro.auth.logins`, and `libro.auth.password_resets` are exported on the private management port; `infra/metrics/alerts.yml` turns them into Prometheus alerts in the `metrics` profile. There is no token denylist or refresh token: per-request account-state checks end a token when its account is deleted, its role changes, or its password changes.
- Free-text request fields (book title, author, genre, description; user names) are validated with `@PlainText`: angle brackets and control characters are rejected (line breaks allowed only in descriptions), and both patch endpoints validate their bodies. The UI renders text through React escaping, bans `dangerouslySetInnerHTML` in lint, and only links https GitHub URLs on the release page (`ui/src/lib/safeUrl.ts`, plus an allow-list in `build-release-history.mjs`).
- API responses carry baseline browser headers from `SecurityConfig` (CSP `default-src 'none'` except on Swagger UI pages, `Referrer-Policy: no-referrer`, `Permissions-Policy`, plus Spring's `nosniff`/frame defaults); HSTS and the UI's CSP stay in Caddy. `RequestBodyLimitFilter` refuses bodies over `libro.http.max-request-body-bytes` (64 KiB) with 413, and Caddy caps API bodies at 1 MB. Error details never echo the requested URL or a rejected parameter value. `.env.example` ships no database credentials; `deploy.sh` rejects placeholder or short database passwords, and creates the public demo student only when `LIBRO_SEED_DEMO=1`, which also requires `LIBRO_DEMO_LOCKED_ACCOUNTS`. `backup.sh` encrypts dumps with `age` when `LIBRO_BACKUP_AGE_RECIPIENT` is set (`restore.sh` decrypts with `LIBRO_BACKUP_AGE_IDENTITY`).
- Stored `LocalDateTime` values use Asia/Manila through `LibraryTime` and the loan `Clock`. Swagger UI and `/v3/api-docs` are off unless `LIBRO_API_DOCS_ENABLED=true`.
- Deployment to the production VM is operated by `scripts/` (`deploy.sh`, `smoke.sh`, `backup.sh`, `restore.sh`, `seed-demo.sh`) on top of `infra/docker-compose.prod.yml`; see the [Operations Runbook](docs/devops/runbook.md). `.github/workflows/cd.yml` builds, scans, and publishes the ARM64 image after CI passes on `main` (a manual run may only release `main` with a green CI run for that commit), and attaches signed SLSA provenance and a CycloneDX SBOM; the deploy job runs `gh attestation verify` before deploying; its `ui` job builds `ui/dist` from the same commit; its deploy job runs only when deployment is enabled and the `production` environment approves, then installs the UI with `scripts/install-ui.sh` after `deploy.sh` succeeds. The optional `metrics` Compose profile adds Prometheus and Grafana (loopback only) against the private management port.
- The environment template is `.env.example`. CI (`.github/workflows/ci.yml`) runs `unit-test`, `integration-test` (`-Pintegration -DskipUTs`, so unit tests run once), `security-scan` (Trivy via `scripts/ci/trivy-scan.sh`, shared with CD), `ui-test` (generated OpenAPI type drift, typecheck, lint, tests, and build), and `e2e-test` (one Playwright journey against the real API); the backend build enforces JDK 25 and an 80% line-coverage floor. The Maven wrapper pins `distributionSha256Sum`.
- Loans are implemented under JWT Bearer authentication. Each Book row represents one physical copy; V4 adds loan history and copy status. V5 adds optional book descriptions and renames the stored monetary value to `replacement_cost` without changing existing values. See [Loan Implementation Guide](docs/guides/loan.md).
- Flyway owns schema changes; Hibernate uses ddl-auto=validate. V11 is the current latest migration and makes `audit_event` append-only (triggers refuse UPDATE, DELETE, TRUNCATE); V10 adds `login_throttle`, V9 adds `users.password_version`, V8 adds loan fine columns, and V7 added fixed-format audit events.
- Fines are live in PHP: `FinePolicy` charges `libro.fines.daily-rate` (default ₱5.00) per started overdue day, capped at the copy's replacement cost, plus the replacement cost for a lost copy; loans due before `libro.fines.effective-from` accrue nothing. The fine is frozen on the loan at return or loss; active overdue loans accrue live. Staff settle a whole fine as PAID or WAIVED (`PUT /app/loans/{loanId}/fine/settle`). Borrowers (STUDENT/FACULTY only) read `GET /app/loans/me/summary` for lifetime count and balance; loan responses carry `outcome` and `fine`. An unpaid balance does not block borrowing.
- Book responses report advisory `available`; the query route filters by `available` and `copyStatus`. Staff account search, safe build info, scoped audit reads, and loan chart aggregates support the UI. Business errors may carry stable upper-snake-case `code` values.
- Packages: core features (`auth`, `book`, `loan`, `user`) use layered sub-packages (`controller`, `service`, `repository`, `entity`, `dto`, `mapper`, `exception`, plus `config` where needed). The smaller `audit` and `info` features contain only layers they need. Shared code is in `global` (`exception`, `response`, `logging`, `openapi`, `time`, `validation`, `web`). Services return response DTOs; entities never reach controllers. See [Architecture design rules](docs/architecture.md#design-rules).
- Errors: a missing resource throws a `ResourceNotFoundException` subclass (404); a broken business rule throws `InvalidRequestException` or a subclass (400). A bare `IllegalArgumentException` is a server fault (500, generic message). Account owner/role checks live in `UserAccessPolicy`.
- Tests mirror the main packages under `src/test/java/app/`. `*Test` classes run in Surefire (`./mvnw verify`), `*IT` classes in Failsafe (`-Pintegration`); `-DskipUTs` turns off Surefire only. Spring tests use `@ActiveProfiles("test")`, and `application-test.properties` layers only test overrides on top of the real `application.properties`.
- Configuration defaults live only in `application.properties`. `docker-compose.yml` passes optional variables only when set, and `.env.example` keeps optional values commented out.
- The `ui/` React/Vite app is documented in the [Web UI guide](docs/guides/web-ui.md). It implements sign-in, student signup, forced password change, catalog and book detail with borrow, My Loans, My Account, and the staff dashboard, loan management, inventory, and accounts pages (directory, create, edit, staff password reset, delete), a public status page (polls `/livez` and `/readyz`), a staff version page (`/app/info`) and release history (generated at build time), and a staff audit log (`/audit`, `GET /app/audit`, filters in the URL, role-scoped by the server). Vite's dev proxy strips the `Origin` header because the API has CORS disabled. `ui/src/api/schema.d.ts` is generated from the running API's OpenAPI document and `ui-test` rejects drift. Vite proxies API requests locally; the opt-in Caddy profile serves a prebuilt `ui/dist`.

These are a snapshot, not a substitute for checking the code when a task changes the relevant area.

## Do

- Keep HTTP handling in controllers, business rules and transactions in services, persistence behind repositories, and entity/DTO mapping explicit.
- Use request and response DTOs at API boundaries. Never accept a JPA entity from a client or return one directly.
- For Java methods you add or materially change, write method-level JavaDocs and line comments that explain the business rules and meaningful implementation steps.
- Keep secrets and real personal data out of source, migrations, docs, tests, logs, and examples. The historical administrator and optional librarian bootstrap accept BCrypt hashes only; no account password or live hash belongs in source control. The one exception is the public demo patron password in [Demo Accounts](docs/guides/demo-accounts.md), which is published on purpose for patron-only accounts with synthetic data; staff credentials stay private.
- Add forward-only Flyway migrations for schema changes once a migration may have been applied to a persistent database. Keep SQL and JPA mappings aligned.
- Preserve the physical-book-copy domain decision and enforce loan ownership from the authenticated principal.
- Update the README, this guide, the engineering reference, OpenAPI, and the roadmap only where their owned facts changed.
- Add focused tests for behavior changes at the appropriate service, MVC/security, or PostgreSQL persistence boundary, in the same package as the class under test.
- Add new not-found or validation failures as subclasses of `ResourceNotFoundException` / `InvalidRequestException` rather than new handler methods.

## Don't

- Don't add refresh tokens, token persistence, or a denylist as incidental JWT changes; those require a separate revocation decision.
- Don't claim JWT or Bearer authentication is live until code and tests enforce it. Loan service rules, route role gates, and authenticated identity have focused tests, and `LoanConcurrencyIT` covers concurrent checkout races on PostgreSQL.
- Don't let public signup choose a privileged role.
- Don't add repository access or domain workflows to controllers, and don't map entities in controllers.
- Don't throw a bare `IllegalArgumentException` for a client error; it maps to 500.
- Don't pass arbitrary client sort properties through to persistence.
- Don't add `dangerouslySetInnerHTML` or build an `href` from data the UI did not author without `safeExternalUrl`; put `@PlainText` on new free-text request fields and validate patch bodies with `@Valid`.
- Don't edit an already-applied migration or destroy a database volume to make a migration pass.
- Don't expose password hashes, stack traces, SQL, database internals, or credentials in API responses.

## Security and migration notes

- Check SecurityConfig, controllers/services, and tests together before changing authentication or access behavior. Route gates and service ownership checks form separate boundaries.
- The filter chain is stateless and accepts credentials only from the Authorization header. If authentication later moves to cookies or sessions, revisit CSRF before changing transport.
- Flyway is the only schema authority. For each schema change, check the fresh-database and previous-version migration paths, then start with Hibernate schema validation enabled.
- Never run docker compose down -v unless the user explicitly requests destruction of that database data.

## Contribution workflow

1. Trace the existing request path and read the relevant source-of-truth docs.
2. Make the smallest cohesive change at the correct layer.
3. Update contract documentation and tests for behavior that changed.
4. Run the appropriate Maven checks described in [Current System Engineering Reference](docs/reference/engineering-reference.md), and report exactly which checks ran.

## Definition of done

- The requested behavior is implemented at its owning layer.
- Tests cover the changed contract and relevant failure/security cases.
- OpenAPI and recruiter-facing docs do not claim behavior that is absent from code.
- Flyway, JPA mappings, and persistence tests agree for schema changes.
- No secret or sensitive user data is included in the diff.
