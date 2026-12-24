# 29. Local authentication: Argon2id, short JWTs, rotating refresh tokens

Date: 2026-12-24

## Status

Accepted

## Context

M3.2 needs authentication that meets CLAUDE.md's security standards. Two clients will use it: the
Android app (tokens in EncryptedSharedPreferences) and, from M4, a web app (refresh token in an
httpOnly cookie, access token in memory). Registration is closed. Sign-in through the user's own
identity provider (Authentik, via OIDC) is a separate step built on top of this, and the
`user_identities` table is already in V1 (ADR 0028). Endurain's documented token model was read
before designing this, and most of what follows matches it.

## Decision

### Accounts

- **No registration endpoint.** The first account comes from the server's `create-user` CLI
  subcommand, run on the host (`docker compose exec server ...`), which reads the password from
  stdin. There are no default credentials, and no account is created at startup.
- **Admins issue invites:** a single-use code, 128 random bits base64url-encoded, that expires
  after 7 days. Only its SHA-256 is stored. Redeeming one creates a user account.
- Passwords are 12 to 256 characters. The upper bound limits how much work one Argon2 call can
  be made to do.
- `TRAILOG_PASSWORD_LOGIN` (default `true`) turns password sign-in off once an identity provider
  is in use. The CLI can always set a password, as a break-glass.

### Password hashing

- **Argon2id** (Bouncy Castle), OWASP's first recommended configuration: m = 19 MiB, t = 2,
  p = 1, a 16-byte salt and a 32-byte hash, stored as a PHC string. Verification reads the
  parameters from the stored string and compares in constant time. A successful sign-in rehashes
  a hash made with older parameters.
- An unknown username still costs one Argon2 verification against a fixed dummy hash, so timing
  does not reveal which usernames exist. Unknown user, wrong password, disabled account and locked
  account all return the same `401 invalid_credentials`.

### Tokens

- **Access token:** a JWT, HS256, valid for 15 minutes. Claims: `iss`, `aud`, `sub` (user id),
  `sid` (session id), `iat`, `exp`. The key comes from `TRAILOG_JWT_SECRET`, at least 32 bytes and
  required. **Every request also checks that the session is live.** That is one primary-key
  lookup, and it is why a logout, revocation or reuse detection ends access at once.
- **Refresh token:** 256 random bits, base64url-encoded, opaque. Only its SHA-256 is stored. It
  expires if unused for 30 days. Its session has an absolute lifetime of 90 days. Both lifetimes
  are constants in one place.
- **Rotation:** every refresh marks the presented token used and issues a new one in the same
  session (the same family).
- **Reuse detection:** presenting a token that was already used revokes the session (reason
  `reuse`), which kills every token in the family and every access token naming the session.
  There is one exception, the **grace window**: if the replacement was issued less than 10 s ago,
  has never been used, and the user agent matches, the replacement is discarded and a new one is
  issued. That covers a mobile client whose refresh response was lost in transit, which is common
  on a phone. Endurain makes the same allowance.
- Sessions record their client type (`web` or `mobile`). A refresh token is accepted only from
  that client type's channel: a cookie for web, the request body for mobile.

### Web cookies and CSRF

- Web sign-in returns the access token in the body. The refresh token goes in a
  `__Host-trailog_refresh` cookie: `HttpOnly; Secure; SameSite=Strict; Path=/`, with no Domain.
- The only cookie-authenticated routes are refresh and logout. They also require an `Origin` on
  the CORS allowlist and an `X-Trailog-Client: web` header, which a cross-site form cannot set.
  Every other route takes the access token from `Authorization: Bearer`, which a browser never
  sends on its own.

### Throttling

- Each client address is rate-limited on the `/api/v1/auth/*` routes (Ktor RateLimit).
- **Progressive backoff per username,** kept in the database (`login_throttle`) so a restart does
  not reset it. Locking starts after 5 consecutive failures, with 1 minute, then doubling per
  further failure, capped at 1 hour. A successful sign-in clears the count. A locked attempt is
  refused without running Argon2.

### Sessions API

- `GET /api/v1/auth/sessions` lists the caller's sessions. `DELETE /api/v1/auth/sessions/{id}`
  revokes one of them. Another user's session id gets 404, never 403, so it is
  indistinguishable from an id that does not exist.
- Changing a password revokes every other session of that user.

### HTTP API

All under `/api/v1`, JSON, unknown fields rejected with `400 bad_request`. Every route under
`/api/v1/auth/` is rate-limited per client address (20 a minute).

| Route | Credential | Result |
|---|---|---|
| `POST /auth/login` `{username, password, clientType}` | none | mobile: `{accessToken, refreshToken, expiresIn}`; web: `{accessToken, expiresIn}` and the cookie |
| `POST /auth/register` `{inviteCode, username, password, clientType}` | invite code | `201`, as login. `400 invalid_invite`, `409 username_taken` |
| `POST /auth/refresh` | refresh token on its channel | as login. `401 invalid_token` |
| `POST /auth/logout` | refresh token on its channel | `204`, also when the session was already over |
| `GET /me` | access token | `{id, username, displayName, role}` |
| `GET /auth/sessions`, `DELETE /auth/sessions/{id}` | access token | own sessions only; `404` otherwise |
| `POST /auth/password` `{currentPassword, newPassword}` | access token | `204`; `403 invalid_credentials` for a wrong current password |
| `POST /invites`, `GET /invites`, `DELETE /invites/{id}` | access token, admin | `403 forbidden` for anyone else |

- **Logout takes the refresh token, not the access token,** on the same channel as refresh
  (body for mobile; cookie plus the CSRF checks for web). Signing out has to work after the
  access token has expired, and the refresh token is the credential being retired.
- **A cookie-channel request** is any request carrying the cookie or `X-Trailog-Client`. It needs
  both the header and an `Origin` that is on the CORS allowlist or is `TRAILOG_PUBLIC_URL` itself
  (a same-origin web app sends its own origin), else `403`.
- **With `TRAILOG_PASSWORD_LOGIN=false`** login, register and password change are not routed at
  all and answer `404` like any unknown path. Refresh, logout, sessions and `/me` stay, because
  identity-provider sessions use them.
- A wrong current password on password change counts towards the per-username backoff, like a
  failed sign-in, so a stolen access token cannot be used to guess the password quickly.
- The invite is checked before the username, so someone without a valid code cannot use
  registration to find out which usernames exist.

### MFA

TOTP is in the backlog. `mfa_factors` exists so it needs no reshaping. When TOTP is built, sign-in
gains an intermediate "MFA required" response. When the identity provider is used, MFA is the
provider's job.

## Consequences

- Every authenticated request costs one extra indexed query. At this scale that is nothing, and
  revocation works.
- Lockout per username lets an attacker lock a known user out, the usual trade-off. The lock is
  capped at an hour, and an identity-provider sign-in is not affected.
- No token or password is ever logged. A test captures the logs over the auth flows and asserts
  this.
