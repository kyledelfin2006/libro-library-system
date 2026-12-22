# JWT Authentication: Implemented Design

**Status:** implemented. This document describes the running application; code and tests remain authoritative.
**Scope:** local login and short-lived JWT Bearer authentication for the existing Libro API.
**Related policy:** [Roles and JWT Guide](security-roles-and-jwt-guide.md), [Engineering Reference](engineering-reference.md).

## Design boundaries

| Concern | Owning implementation | Boundary |
| --- | --- | --- |
| Login HTTP contract | `AuthController`, `LoginRequestDTO`, `TokenResponseDTO` | Accept university ID and password only; no caller-selected role or claims |
| Credential verification | `AuthService`, `AuthenticationManager`, `LibroUserDetailsService`, `PasswordConfig` | Spring Security loads the stored account and verifies the BCrypt hash |
| Token issuance | `AuthService`, `JwtConfiguration` | Nimbus encoder signs one HS256 access token from the authenticated name and one `ROLE_...` authority |
| Token validation | Spring Security Resource Server and `JwtConfiguration` | Decoder validates signature, issuer, audience, time claims, required subject, and one known role before route authorization |
| Route-level authorization | `SecurityConfig` | Exact public POST routes; existing role matchers; unmatched routes require authentication |
| Ownership and target-role rules | `UserService`, `LoanService` | Uses the authenticated university ID and authorities; a valid token does not bypass service rules |
| Login errors | `GlobalExceptionHandler` | Unknown account and wrong password share one generic 401 response |
| Bearer errors | Spring Security Resource Server | Invalid/missing credentials are rejected in the filter chain before MVC advice |
| API schema | `OpenApiConfig`, controller annotations | Protected operations use HTTP Bearer/JWT; signup and login are public |
| Account state | `AccountStateFilter` → `AccountStateService` | After the signature check, each request reads the token's account: deleted account, changed role, or changed password version (`pwv`) → 401; `mustChangePassword` → only `GET /app/users/me` and the owner's password route (403 `PASSWORD_CHANGE_REQUIRED`) |
| Persistence | V9 `users.password_version`, V10 `login_throttle` | No token table, refresh-token store, or denylist; the password version is a counter on the account, and the throttle table holds per-ID failure counts |

## HTTP contract

| Method and path | Authentication | Contract |
| --- | --- | --- |
| `POST /app/users/signup` | Public | Existing signup contract; service always assigns `STUDENT`; 429 when the client IP exceeds its configured quota |
| `POST /app/auth/login` | Public | Validated credentials in; 200 token response on success; 400 for invalid request shape; generic 401 for rejected credentials; 429 when the client IP exceeds its configured quota |
| `GET /livez, GET /readyz` | Public | Liveness/readiness only; details are hidden and only the health endpoint is exposed |
| All other application routes | Bearer token required | Existing role, ownership, and response contracts continue to apply |

Login request:

```json
{"universityId":"2025-4321","password":"<user supplied password>"}
```

For login and signup, Spring Security first permits the public route. Spring MVC then matches the route and calls `PublicRouteRateLimitInterceptor` before binding or validating the request body. If the client IP is over that route's quota, the interceptor returns HTTP 429 with `Retry-After` and the normal `ErrorResponse` body; it does not invoke the controller or service. Requests within quota continue through normal body validation and endpoint handling.

The limiter keys on the servlet container's `getRemoteAddr()`. `SERVER_FORWARD_HEADERS_STRATEGY` accepts `none` (default) or `native`; use `native` only when the app port is reachable exclusively through the trusted load balancer or reverse proxy. Tomcat then resolves the forwarded client address before MVC. The interceptor does not parse `X-Forwarded-For` directly, so unprocessed client-supplied headers cannot rotate the quota. Gateway throttling remains necessary because in-memory counters are per process.

Successful response:

```json
{"success":true,"message":"Success","data":{"accessToken":"<signed-token>","tokenType":"Bearer","expiresIn":900},"timestamp":1720000000000}
```

The login response includes `Cache-Control: no-store` and `Pragma: no-cache`. Send the token only as `Authorization: Bearer <token>`. Query parameters, form fields, cookies, and HTTP Basic are not accepted as authentication. Use HTTPS outside local development and redact Authorization headers from access logs.

## Token rules

| Element | Issued value | Validation rule |
| --- | --- | --- |
| Algorithm | `HS256` | Decoder is pinned to HS256; no algorithm negotiation or fallback |
| `iss` | `libro-api` by default | Must exactly match configured issuer |
| `sub` | Authenticated university ID | Must be present and non-blank; becomes `Authentication.getName()` |
| `aud` | One configured API audience, `libro-api` by default | Must contain exactly the configured audience |
| `roles` | One-element array, e.g. `["STUDENT"]` | Must contain exactly one known `UserRole`; maps to `ROLE_STUDENT` and equivalent authorities; must still equal the stored role |
| `pwv` | The account's password version at sign-in | Must equal the stored `password_version`; a missing claim counts as 0 |
| `kid` (header) | First 8 bytes of the signing key's SHA-256, in hex | Names the key; the current key and any `LIBRO_JWT_PREVIOUS_SECRETS_BASE64` key may verify |
| `iat` | UTC issuance instant | Required and may not be more than 30 seconds in the future |
| `exp` | `iat` plus configured lifetime | Required, after `iat`, and no more than 900 seconds after it |
| `nbf` | Omitted by the issuer | If present, Spring timestamp validation enforces it with 30 seconds of clock skew |
| Other profile or credential claims | Omitted | Password, password hash, name, email, course, and major are never included |

The default access lifetime is 900 seconds. `LIBRO_JWT_ACCESS_TOKEN_TTL_SECONDS` may lower it but cannot raise it above 900. Timestamp validation permits 30 seconds of clock skew, so a token may remain valid up to 930 seconds after issuance when clocks are synchronized.

## Authorization boundaries

`SecurityConfig` preserves the established route-role policy. `UserService` and `LoanService` apply finer ownership and target-role rules after the filter chain authenticates the caller.

| Route group | Filter-chain rule | Service-level rule |
| --- | --- | --- |
| `POST /app/users/signup`, `POST /app/auth/login` | Public | Signup pins role to `STUDENT`; login derives role from authenticated account |
| `POST /app/users/faculty`, `POST /app/users/administrators` | `LIBRARIAN` | Each operation pins the created account to its intended role |
| User directory | `ADMINISTRATOR` or `LIBRARIAN` for `GET /app/users` | Administrators see student/faculty accounts; librarians may also see administrators |
| User profile routes | Authenticated library roles | Owner access plus staff-to-target-role limits; another librarian cannot be managed |
| Owner password change | Authenticated library roles | Owner proves current password and clears the recovery flag |
| Staff password reset | `ADMINISTRATOR` or `LIBRARIAN` | No self-reset; assistants may reset student accounts, only librarians reset faculty and assistants; librarian accounts are excluded |
| User deletion | Authenticated library roles | Student/faculty owners may delete themselves; staff may delete permitted target roles; librarian accounts and staff self-deletion are blocked; loan history causes 409 |
| Book reads | Any of the four roles | Existing catalog rules |
| Book writes | `ADMINISTRATOR` or `LIBRARIAN` | Existing catalog validation and copy-state rules |
| Loan checkout and return | `STUDENT` or `FACULTY` | Borrower is `Authentication.getName()`; only own active loan may be returned |
| Loan lost resolution | `ADMINISTRATOR` or `LIBRARIAN` | Target borrower role remains scoped by `LoanService` |
| Own loan history | Any of the four roles | History is selected by authenticated subject |
| Another patron's loan history | `ADMINISTRATOR` or `LIBRARIAN` | Target-role visibility remains scoped in `LoanService` |
| Any route added without a matcher | Authenticated by default | Add an explicit rule only after reviewing the boundary |

Full role meanings and account-operation details are in the [role policy](security-roles-and-jwt-guide.md#role-policy).

## Runtime settings

| Environment variable | Application property | Default | Rule |
| --- | --- | --- | --- |
| `LIBRO_JWT_SECRET_BASE64` | `libro.security.jwt.secret-base64` | None | Required; valid Base64 that decodes to at least 32 bytes; missing, malformed, or short keys stop startup |
| `LIBRO_JWT_PREVIOUS_SECRETS_BASE64` | `libro.security.jwt.previous-secrets-base64` | blank | Comma-separated retired keys that verify but never sign; each must decode to at least 32 bytes |
| `LIBRO_JWT_ISSUER` | `libro.security.jwt.issuer` | `libro-api` | Non-blank exact issuer |
| `LIBRO_JWT_AUDIENCE` | `libro.security.jwt.audience` | `libro-api` | Non-blank single audience |
| `LIBRO_JWT_ACCESS_TOKEN_TTL_SECONDS` | `libro.security.jwt.access-token-ttl-seconds` | `900` | Positive and at most 900 seconds |
| `LIBRO_LOGIN_RATE_LIMIT_REQUESTS` | `libro.security.rate-limit.login.requests` | `20` | Positive per-IP login quota in each fixed window |
| `LIBRO_LOGIN_RATE_LIMIT_WINDOW_SECONDS` | `libro.security.rate-limit.login.window-seconds` | `60` | Positive and at most 86400 seconds |
| `LIBRO_SIGNUP_RATE_LIMIT_REQUESTS` | `libro.security.rate-limit.signup.requests` | `10` | Positive per-IP signup quota in each fixed window |
| `LIBRO_SIGNUP_RATE_LIMIT_WINDOW_SECONDS` | `libro.security.rate-limit.signup.window-seconds` | `3600` | Positive and at most 86400 seconds |
| `LIBRO_LOGIN_THROTTLE_MAX_FAILURES` | `libro.security.login-throttle.max-failures` | `5` | Failed sign-ins per university ID per window before a block |
| `LIBRO_LOGIN_THROTTLE_WINDOW_SECONDS` | `libro.security.login-throttle.window-seconds` | `900` | Counting window |
| `LIBRO_LOGIN_THROTTLE_BLOCK_SECONDS` | `libro.security.login-throttle.block-seconds` | `900` | How long a blocked ID is refused |
| `LIBRO_RATE_LIMIT_MAX_TRACKED_CLIENT_ROUTES` | `libro.security.rate-limit.max-tracked-client-routes` | `10000` | At least 2; bounds in-memory route/address counters |
| `SERVER_FORWARD_HEADERS_STRATEGY` | `server.forward-headers-strategy` | `none` | `none` or `native`; only use `native` behind a trusted proxy with direct app access blocked |
| `LIBRO_CORS_ALLOWED_ORIGINS` | `libro.security.cors.allowed-origins` | blank | Comma-separated exact origins; wildcards rejected and credentials disabled |

Generate the key from cryptographically secure randomness and provide it through an untracked local environment file or deployment secret manager. For example, `openssl rand -base64 32` generates 32 random bytes and encodes them. Do not commit a real key, put one in a migration, or log one. Every application replica must share the same active key and issuer/audience settings. To rotate without signing anyone out, move the current value into `LIBRO_JWT_PREVIOUS_SECRETS_BASE64`, set a new `LIBRO_JWT_SECRET_BASE64`, restart, and remove the old key after one token lifetime (15 minutes). To sign everyone out (a leaked key), replace the key without listing the old one.

## Software design and request flows

| Flow stage | Component | Rule and result |
| --- | --- | --- |
| 1. Bind login | `AuthController` → `LoginRequestDTO` | Validates `####-####` university ID and non-blank password, capped at 72 characters; password is write-only and DTO has no role field |
| 1a. Refuse a blocked ID | `AuthService` → `LoginThrottleService` | A university ID with an active block gets 429 `LOGIN_THROTTLED` before any password work; every failure is counted against the submitted ID and audited (`LOGIN_FAILED`, `LOGIN_BLOCKED`), and a success clears the count |
| 2. Check BCrypt input boundary | `AuthService` and `PasswordPolicy` | Passwords must satisfy the 8–72 character complexity policy and stay at or below 72 UTF-8 bytes; signup, password change, and login apply the byte rule before BCrypt work |
| 3. Authenticate | `AuthenticationManager` → `DaoAuthenticationProvider` → `LibroUserDetailsService` → `UserRepository` | Looks up the account by university ID and verifies its stored hash using the existing BCrypt `PasswordEncoder` |
| 4. Build trusted claims | `AuthService` | Takes subject and one role from the successful `Authentication`, and the stored password version as `pwv`; sets configured issuer/audience and UTC `iat`/`exp` |
| 5. Sign response | `JwtEncoder` from `JwtConfiguration` | Nimbus signs HS256; controller returns Bearer token with no-store cache headers |
| 6. Read protected request | Spring Security Resource Server | Reads Authorization header only; decoder validates signature and claims; converter maps role to existing authority |
| 6a. Check account state | `AccountStateFilter` | Loads the account; rejects a deleted account, changed role, or changed password version; limits a `mustChangePassword` account to the password routes |
| 7. Apply permissions | `SecurityConfig` → controller → service | Route role gate runs first; service receives the verified subject and enforces ownership/target-role rules |

The protected-request path loads the account by its indexed university ID once per request. That single read lets account deletion, a role change, or a password change or reset end existing tokens immediately, without a denylist or refresh tokens.

## Error and exception boundaries

| Condition | HTTP result | Response boundary |
| --- | --- | --- |
| Missing or malformed login JSON; invalid university ID; blank or over-72-character password | 400 | Shared `ErrorResponse` validation shape; password values are not echoed |
| Password exceeds 72 UTF-8 bytes at login | 401 | Same generic response as other rejected credentials |
| Password exceeds 72 UTF-8 bytes at signup or password change | 400 | Shared validation response; no password value is echoed |
| Unknown university ID or incorrect password | 401 | `{"error":"Authentication failed","details":"University ID or password is incorrect",...}` for both cases |
| University ID has too many recent failed sign-ins | 429 | `LOGIN_THROTTLED` with `Retry-After`; same response whether or not the ID exists |
| Token's account deleted, role changed, or password changed since issue | 401 | Standard JSON body with `WWW-Authenticate: Bearer error="invalid_token"` |
| Account must change its password and the route is not a password route | 403 | `PASSWORD_CHANGE_REQUIRED` |
| Login/signup client IP has used its configured quota | 429 | Shared `ErrorResponse` JSON and `Retry-After`; MVC interceptor short-circuits before body binding, controller, or service invocation |
| Missing, malformed, expired, not-yet-valid, wrong-signature, wrong-key, wrong-algorithm, wrong-issuer, wrong-audience, or invalid-claims Bearer token | 401 | Standard JSON error body with `WWW-Authenticate: Bearer`, written by `JsonSecurityErrorHandler` before MVC runs |
| Valid token without required route role | 403 | Standard JSON error body written by `JsonSecurityErrorHandler` |
| Valid token but owner/target role rule fails | Existing service/API response | JWT does not change service-level access checks; selected resources may retain the existing 404 concealment behavior |
| Authentication provider/database failure | 500 generic server response | Not disguised as invalid credentials; internal details are not returned |
| Missing, malformed, or undersized JWT secret at startup | Application startup fails | No fallback development key exists |

Login errors, Resource Server 401/403 errors (through `JsonSecurityErrorHandler`) and 429 responses all use the shared `ErrorResponse` JSON shape, including `requestId`. The filter response does not include decoder exception detail, key material, or claim values.

## Validation matrix

| Case | Expected result | Coverage |
| --- | --- | --- |
| Public signup and login | Reach their controllers without a Bearer token | `SecurityFlowMvcTest` |
| Repeated request beyond configured public-route quota | 429 with positive `Retry-After`; independent route/IP counters | `PublicRouteRateLimitInterceptorTest` |
| Correct credentials | Login returns a token that authenticates a protected book request | `SecurityFlowMvcTest` |
| Unknown account vs wrong password | Same generic 401 details | `SecurityFlowMvcTest` |
| 72 UTF-8 password bytes vs multibyte overflow | Exactly 72 accepted by the shared boundary; overflow rejected before BCrypt | `UserServiceTest`, `SecurityFlowMvcTest` |
| Issued token claim set | Subject/role/lifetime correct; no password or profile claims | `SecurityFlowMvcTest` |
| Basic credentials | 401; no repository/controller call | `SecurityFlowMvcTest` |
| Missing or malformed Bearer token | 401 | `SecurityFlowMvcTest` |
| Altered signature or different key | 401 | `SecurityFlowMvcTest` |
| `alg=none` or HS384 | 401 | `SecurityFlowMvcTest` |
| Expired beyond 30-second skew; future `nbf` or `iat` | 401 | `SecurityFlowMvcTest` |
| Wrong issuer/audience, extra audience, absent subject/role, unknown/duplicate role, excessive lifetime | 401 | `SecurityFlowMvcTest` |
| Token supplied in query string or cookie | 401 | `SecurityFlowMvcTest` |
| Valid student token writes book; librarian/administrator writes book | 403 / allowed | `SecurityFlowMvcTest` |
| Unsafe Bearer API operation without CSRF token | Reaches route authorization/controller | `LoanSecurityMvcTest` |
| Blocked university ID | 429 with `Retry-After` before account lookup | `SecurityFlowMvcTest`, `LoginThrottleServiceTest`, `LoginThrottleRepositoryIT` |
| Deleted account, changed role, changed password version, required password change | 401 / 401 / 401 / 403 before the controller | `AccountStateServiceTest`, `AccountStateFilterMvcTest` |
| Token signed by a retired key during rotation | Verifies; rejected once the key is removed | `JwtConfigurationTest` |
| Generated OpenAPI | Bearer on protected operations; no scheme on signup/login; login schema and errors documented | `OpenApiMvcTest` |

The normal Maven test suite exercises the real filter and decoder with signed compact tokens. PostgreSQL integration tests cover the throttle table (`LoginThrottleRepositoryIT`) and the V9 column through the migration tests.

## Accepted limits and deployment requirements

| Limit | Current decision |
| --- | --- |
| Revocation | No refresh tokens, token registry, or denylist. Account deletion, role changes, and password changes or resets end existing tokens on their next request through the per-request account check. A stolen token for an unchanged account stays usable until it expires. |
| Public route abuse | In-app fixed-window limits cover login and signup by remote IP. State is bounded, per process, and resets on restart; at capacity, an older counter can be evicted. Fixed windows can allow a boundary burst. Trusted client-IP handling is available through `SERVER_FORWARD_HEADERS_STRATEGY=native` behind the `proxy` profile, and `libro.rate_limit.rejections` and `libro.auth.logins` metrics support monitoring. The per-account throttle is in PostgreSQL, so it is shared by all instances and survives restarts. `infra/metrics/alerts.yml` alerts on failure bursts and throttling. Shared gateway throttling remains a deployment requirement before multi-instance scaling. |
| Token theft | A bearer token can be replayed by anyone holding it until expiry. Use HTTPS, short lifetime, header-only transport, no-store responses, and log redaction. |
| Browser storage | The API does not accept cookies. If a client later stores tokens in cookies, revisit CSRF; prefer a deliberate browser storage design and mitigate XSS. |
| Key rotation | One current HS256 key signs; retired keys in `LIBRO_JWT_PREVIOUS_SECRETS_BASE64` still verify, so rotation signs no one out. Use asymmetric keys only if verification moves to separate services. |
| External identity | This API issues its own tokens; it is not an OAuth authorization server and does not implement institutional SSO or third-party consent flows. |

## Revocation policy

There is still no denylist, token table, or refresh token. Instead, every authenticated request reads the token's account once and compares it with the token: a deleted account, a different stored role, or a different password version (`pwv`, incremented by every owner change and staff reset) makes the token invalid at once. This closes the window that a purely stateless design leaves after a password change, role change, or account deletion. What remains is replay of a stolen token for an account that has not changed, bounded by the 15-minute lifetime; changing the password ends it.

For the first browser UI, handle token expiry with a small re-authentication prompt and return the user to the page they were using after login. The API currently has no refresh endpoint; its access token lasts at most 15 minutes, not 20. Revisit refresh-token design only if staff usage shows that this interruption is a material problem.
