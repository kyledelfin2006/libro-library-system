# Libro Roles and JWT Guide

This guide records the live role, account, loan, and JWT policy. The detailed as-built JWT design and validation matrix is in [JWT Authentication Design](jwt-authentication-design.md).

## Current state

- `POST /app/auth/login` authenticates through Spring Security, `LibroUserDetailsService`, and BCrypt, then issues a 15-minute HS256 access token.
- Protected routes accept JWT Bearer tokens only. The filter chain is stateless and CSRF is disabled for the header-only API. Signup and login are the only public application POST routes.
- Public login and signup requests are limited per client IP using configurable in-memory windows. The limits are per app instance and reset on restart; gateway throttling remains required before public exposure and multi-instance deployment. Separately, a per-account throttle stored in PostgreSQL refuses a university ID (429 `LOGIN_THROTTLED`) for 15 minutes after 5 failed sign-ins within 15 minutes, from any IP address; it applies equally to unregistered IDs, so it reveals nothing about registration.
- After the signature check, `AccountStateFilter` loads the token's account on every request. It rejects the token (401) if the account was deleted, its role no longer matches, or its password version (`pwv` claim, V9) changed since issue; and while `mustChangePassword` is true it allows only `GET /app/users/me` and the owner's password route (403 `PASSWORD_CHANGE_REQUIRED`).
- `UserRole` contains `STUDENT`, `FACULTY`, `ADMINISTRATOR`, and `LIBRARIAN`; Flyway V3 adds the librarian value to the accepted database role constraint.
- Role and account boundaries below remain in force under JWT. No librarian is seeded by migration; operators can opt into an idempotent first-account startup provisioner with a complete account definition and BCrypt hash.
- Loan routes and persistence are implemented under JWT. A `Book` row represents one physical copy; only one active loan may reference a copy, and a copy marked lost cannot be loaned again.

## Role policy

Role names describe library access levels, not school job titles:

- `LIBRARIAN` is the librarian of the library and has the highest library-management authority.
- `ADMINISTRATOR` means a library assistant, such as fellow faculty, student assistants, or volunteers. It does not mean a system administrator.
- `FACULTY` means school faculty using the library as patrons.
- `STUDENT` means students using the library as patrons.

| Role | Can do | Cannot do | Loan permissions |
|---|---|---|---|
| `STUDENT` | View/search books; manage and delete their own account; create a student account through public signup | View/manage other users; add, update, or delete books; create privileged accounts | Borrow and return own loans; view own loan history |
| `FACULTY` | Same patron permissions as students; manage and delete their own account | Self-register as faculty; view/manage other users; add, update, or delete books | Same loan permissions as students |
| `ADMINISTRATOR` (library assistant) | View and edit student/faculty accounts; reset student passwords; delete student/faculty accounts; add, update, and delete books; manage own profile/password | Create accounts; reset faculty passwords; manage/delete administrator or librarian accounts; delete own account | Cannot borrow or return books; view own history and student/faculty loan histories |
| `LIBRARIAN` | Create faculty and administrator accounts; view, edit, reset, and delete student/faculty/administrator accounts; add, update, and delete books; manage own profile/password | Manage/delete another librarian account; delete own account | Cannot borrow or return books; view own history and student/faculty/administrator loan histories |

`FACULTY` has the same patron permissions as `STUDENT`. Administrators inherit the patron book permissions. The librarian can manage the library collection and user groups listed above. Neither staff role can change another librarian's account. Account roles are selected by the service, never by a submitted request role.

Account boundaries:

- Public `POST /app/users/signup` always creates `STUDENT`; a submitted role must never grant privileges.
- Only `LIBRARIAN` may create a school faculty account through `POST /app/users/faculty` or a library assistant through `POST /app/users/administrators`.
- `GET /app/users` lists student and faculty accounts for administrators; the librarian can also list administrator accounts. Optional `role` and `q` filters stay within that scope; a privileged role filter outside the scope returns 403.
- A student or faculty caller who names any university ID other than their own gets 403 before the account is looked up (read, update, password, delete), so the response never shows whether that ID exists. Public signup reports a duplicate ID or email with one generic message (`ACCOUNT_ALREADY_EXISTS`).
- `GET /app/users/{universityId}` is available to the owner. Administrators may additionally read student/faculty profiles. Librarians may additionally read student/faculty/administrator profiles, but no staff role may read another librarian's profile.
- `GET /app/users/me` loads the authenticated account's current public profile using the token subject. It returns 404 if that account has since been deleted.
- Profile PATCH/PUT are available to owners and staff within their target-role scope. `PUT /app/users/{universityId}/password` is owner-only and requires the current password; it clears `mustChangePassword`. `PUT /app/users/{universityId}/password/reset` is staff-only and sets a temporary password plus `mustChangePassword=true`. Assistants may reset students; only the librarian may reset faculty and assistants, because a reset gives the caller a working password for the account. Both a change and a reset increment the account's password version, which ends every earlier token. No one may reset a librarian or their own account through this route. Faculty and library-assistant accounts created by the librarian also start with `mustChangePassword=true`; public student signup does not.
- `DELETE /app/users/{universityId}` allows students/faculty to delete themselves, administrators to delete students/faculty, and librarians to delete students/faculty/administrators. Administrator and librarian accounts cannot delete themselves; librarian accounts cannot be deleted through this route.
- Passwords that meet the composition rule but are a common word padded with digits or symbols, or that contain the account's university ID or email local part, are refused at signup, owner change, and staff reset (`PASSWORD_TOO_WEAK`).
- Accounts listed in `LIBRO_DEMO_LOCKED_ACCOUNTS` (public demo accounts with a published password) refuse owner profile changes, owner password changes (except finishing a required change), and self-deletion (`DEMO_ACCOUNT_LOCKED`).
- To preserve loan history and its foreign-key references, account deletion returns HTTP 409 while any loan record references that user.

Use Spring authorities named `ROLE_STUDENT`, `ROLE_FACULTY`, `ROLE_ADMINISTRATOR`, and `ROLE_LIBRARIAN`. Keep authorization rules in the security layer and ownership checks in the service layer, where the authenticated university ID is passed explicitly. Do not trust a user ID in a request body to identify the caller.

## Loan API and persistence

Loans are implemented as a separate feature under `app.loan`, following the existing feature-oriented package structure.

| Method | Path | Purpose | Access |
|---|---|---|---|
| POST | `/app/loans/{bookId}` | Borrow one physical copy for the authenticated user | Students/faculty only; at most three active loans and no overdue active loan |
| PUT | `/app/loans/{loanId}/return` | Return the caller's active loan | Students/faculty only; own loan only |
| PUT | `/app/loans/{loanId}/lost` | Staff closes an active loan as lost and marks the copy lost | Library assistants: student/faculty; librarians: student/faculty/library assistants |
| GET | `/app/loans/me` | View the caller's loan history, including active and terminal loans | All roles |
| GET | `/app/loans` | Paginated library-wide list, optionally filtered by status, overdue loans, or borrower | Administrators: student/faculty loans; librarians: student/faculty/administrator loans |
| GET | `/app/loans/activity` | Weekly checkout and return counts for dashboard charts | Same staff borrower-role scope as `/app/loans` |
| GET | `/app/loans/top-titles` | Most borrowed title/author groups | Same staff borrower-role scope as `/app/loans` |
| GET | `/app/loans/users/{universityId}` | View a patron's loan history | Administrators: students/faculty; librarians: students/faculty/administrators |

`GET /app/info` and `GET /app/audit` require `ADMINISTRATOR` or `LIBRARIAN`. Audit reads also enforce the stored staff role: assistants see student/faculty account events and book/loan events; librarians see all events. Assistants requesting an `actorRole` or `targetRole` of `ADMINISTRATOR` or `LIBRARIAN` receive 403. Audit filters and paging are specified in the [Engineering Reference](engineering-reference.md#endpoint-inventory).

The borrower is always derived from the authenticated principal. The client supplies a book ID to borrow, never a borrower ID. Loan responses contain a DTO, not JPA entities.

Only students and faculty may create loans or return their own loans. Administrators (library assistants) and librarians cannot borrow or return books, but can view their own history through `/app/loans/me`. They may also view other patrons' histories within the role boundaries above. A borrower may have at most three active loans. A borrower with any overdue active loan cannot borrow another copy. Overdue is calculated when needed and is not stored. Library assistants and librarians can mark permitted active patron loans as lost; the action records who and when and marks the physical copy unavailable. Penalties and repeat-offender rules are out of scope for the current loan implementation.

The `Loan` entity references one `User` and one `Book`, with `borrowedAt`, `dueAt`, `status`, nullable `returnedAt`, and optional loss audit fields. `ACTIVE`, `RETURNED`, and `LOST` are event-driven states; overdue is calculated at read time. Writes run in `LoanService` transactions. The service checks availability for a clear error, and PostgreSQL enforces the concurrency invariant with a partial unique index on `book_id` where `status = 'ACTIVE'`. Loan rows are preserved; user and book deletion are blocked while loan history exists.

The approved loan period is 14 calendar days with no weekend or holiday extension. The service obtains timestamps using `LocalDateTime.now` with an Asia/Manila `Clock`, independent of the server timezone. `LocalDateTime` itself carries no zone or UTC offset; the API treats those values as Manila-local time. A book copy with any loan history cannot be deleted; return HTTP 409 and preserve its loan rows. Marking a loan lost records the staff member and time, closes that loan, and marks the physical copy `LOST`; lost copies cannot be borrowed or deleted. Monetary penalties and borrower suspension are out of scope.

## JWT login and request validation

| Boundary | Live rule |
| --- | --- |
| Login | Public `POST /app/auth/login`; `universityId` and `password` only; BCrypt verification goes through `AuthenticationManager` |
| Password boundary | 8–72 characters with the required complexity; no more than 72 UTF-8 bytes before BCrypt at signup, password change, and login |
| Credential failure | Unknown university ID and incorrect password return the same generic HTTP 401 |
| Token | HS256; 15-minute maximum; issuer and audience are configurable; subject is university ID; exactly one known role is included |
| Bearer transport | `Authorization: Bearer <token>` only; query strings, form fields, cookies, and HTTP Basic are rejected |
| Validation | Signature, HS256 algorithm, issuer, single audience, time claims, non-blank subject, and one known role are checked before authorization |
| Route authorization | Existing role matchers remain in `SecurityConfig`; ownership and target-role checks remain in `UserService` and `LoanService` |
| Runtime state | No session, refresh token, token table, or denylist; each request reads the account row for the state check; CSRF is disabled while only Authorization-header credentials are accepted |
| Secret | `LIBRO_JWT_SECRET_BASE64` is required and must decode to at least 32 bytes; no default or source-controlled secret is used. Tokens carry a `kid`; retired keys in `LIBRO_JWT_PREVIOUS_SECRETS_BASE64` still verify during a rotation |
| Stale claims | Account deletion, a role change, or a password change or reset ends existing tokens on their next request (401) |
| Deployment | Require HTTPS (the optional `proxy` Compose profile terminates TLS with Caddy) and log redaction; app-level limits are per instance, so gateway throttling, trusted client-IP handling, and monitoring are required before public exposure |

The login response is an `ApiResponse` whose `data` contains `accessToken`, `tokenType: "Bearer"`, `expiresIn: 900`, and `mustChangePassword`, with no-store cache headers. `GET /app/users/me` also reports the stored flag. While the flag is true the server refuses every other route (403 `PASSWORD_CHANGE_REQUIRED`), so the client sends the owner straight to the password change. A successful change ends the token that made it, so the client signs in again with the new password. Detailed claim rules, configuration keys, and error responses are in [JWT Authentication Design](jwt-authentication-design.md).

## Verification boundaries

- `SecurityFlowMvcTest` exercises login through the real `AuthenticationManager` and BCrypt provider, then passes the issued compact token through the real Resource Server filter and decoder.
- The security MVC suite covers missing, malformed, altered-signature, wrong-key, wrong-algorithm, expired, future-`nbf`, wrong-issuer/audience, invalid-role, query/cookie transport, Basic rejection, generic login failures, and role denials.
- `OpenApiMvcTest` checks the generated Bearer scheme and the public signup/login declarations.
- Loan/account service tests continue to cover identity ownership and target-role rules. PostgreSQL integration tests remain for database behavior; no JWT schema migration is required.
