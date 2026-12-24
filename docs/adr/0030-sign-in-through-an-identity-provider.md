# 30. Sign-in through an identity provider (OpenID Connect, Authentik)

Date: 2026-12-24

## Status

Accepted

## Context

The developer runs Authentik at home and signs in to their other self-hosted services through it.
Trailog should work the same way: people who can use the instance are managed in one place, MFA
is Authentik's job, and nobody needs a separate Trailog password. Local password sign-in
(ADR 0029) stays available for instances without an identity provider and as a break-glass.

CLAUDE.md forbids network calls to any domain the user does not control. An identity provider is
a network dependency, so this needs to be explicit about where requests go.

`user_identities (issuer, subject)` has been in the schema since V1 (ADR 0028) for this.

## Decision

### Trailog is a confidential OIDC client, and still issues its own tokens

The server is an OpenID Connect relying party of exactly one issuer, configured by the operator.
It uses the authorization code flow with a client secret. After a successful sign-in it starts an
ordinary Trailog session (`auth_sessions.method = 'oidc'`) with the same access and refresh tokens
as a password sign-in. Refresh, logout, session listing and revocation are unchanged.

The **server brokers the flow**; the app never talks to Authentik's token endpoint:

- There is one token model. Every client and every route deals only in Trailog tokens, and
  revocation, reuse detection and session listing work the same for both sign-in methods.
- The client secret stays on the server. A secret shipped in an app is not secret.
- The app needs no OIDC library. It opens a browser tab and handles a redirect.
- Disabling a user in Trailog (or removing them from the required group in Authentik) takes
  effect at the next sign-in, and existing sessions can be revoked as usual.

### Egress

Trailog makes **no request to any identity provider unless `TRAILOG_OIDC_ISSUER` is set**, and
then only to that issuer: its discovery document, and the JWKS, token and userinfo endpoints
the discovery document names. The issuer is the operator's own server (their Authentik), so this
is not third-party egress. Nothing is fetched at startup. The first sign-in loads discovery; it is
cached for an hour, and a failed refresh keeps the previous copy. Signing keys are cached by
Nimbus's JWKS source, which refetches on an unknown key id, so key rotation needs nothing from
the operator. Every request has a 5 s connect and 10 s read timeout and follows no redirects.

### The flow

PKCE on both legs: between the client and Trailog, and between Trailog and the provider.

1. `GET /api/v1/auth/oidc/start?clientType&redirectUri&codeChallenge&codeChallengeMethod=S256[&state]`
   The client (the app in a Custom Tab, or the web app by navigation) sends its redirect URI, its
   own PKCE challenge and optionally its own state. The redirect URI must be on an allowlist:
   - mobile: exactly `io.github.martinzitka.trailog:/oauth2redirect`, or the debug build's
     `io.github.martinzitka.trailog.debug:/oauth2redirect`;
   - web: an absolute http(s) URL whose origin is `TRAILOG_PUBLIC_URL` or on `TRAILOG_CORS_ORIGINS`,
     with no user info and no fragment.

   Anything else is a `400 invalid_request` with no redirect, because the redirect URI itself may be
   the bad part. Trailog stores a row in `oidc_states` (the state's SHA-256, a fresh nonce, a fresh
   PKCE verifier for the provider leg, and the client's parameters; 10 minutes) and redirects to
   the provider's authorization endpoint. If the provider's discovery cannot be loaded, the answer is
   `503 idp_unavailable` and the user is sent nowhere.
2. `GET /api/v1/auth/oidc/callback?code&state` (or `error`) The state row is deleted as it is read,
   so it works once. Unknown, used or expired state: `400 invalid_state`, no redirect. Otherwise
   Trailog redeems the code (`client_secret_basic`, or `client_secret_post` if that is all the
   provider supports) and validates the ID token with Nimbus: signature against the provider's JWKS,
   `iss`, `aud`, `exp`, `iat` (60 s skew) and the nonce. The algorithm must be one discovery
   advertises *and* asymmetric (RS, PS, ES, EdDSA). `none` is never accepted, and neither is HS*,
   because an HMAC ID token is keyed with the client secret. Authentik falls back to HS256 when its
   provider has no signing key, and Trailog then answers 503 and logs why. If a required group is
   configured and the ID token has no `groups` claim, the userinfo endpoint is asked, and its `sub`
   must match. Then the user is found or created (below) and Trailog redirects to the client's
   redirect URI with `?code=<login code>&state=<client state>`. Every failure redirects there with
   `?error=` and one of `access_denied`, `idp_error`, `not_in_group`, `account_disabled` or
   `invalid_request`. The provider's own error description is never passed on.
3. `POST /api/v1/auth/oidc/exchange {code, codeVerifier, clientType}` The login code is 256 random
   bits, stored as a SHA-256, valid for 60 seconds, bound to one user, one client type and the
   client's challenge, and deleted on the first attempt, so a wrong verifier burns it. The verifier
   is checked with S256 in constant time. A success answers exactly like a password sign-in. Any
   failure is `400 invalid_grant`, whatever the reason.

`GET /api/v1/auth/methods` (unauthenticated) returns `{"password": bool, "oidc": {"displayName"} | null}`
so a client knows which buttons to show. All of these are under the `/auth` rate limit.

The login code is bound to the client's PKCE challenge, so a code injected into someone else's
browser cannot be exchanged by their client: it does not hold the verifier. The client's state
lets it drop a response to a sign-in it did not start. The login code travels in a redirect URL,
which is why it is short-lived, single-use and useless without the verifier. `Referrer-Policy:
no-referrer` and `Cache-Control: no-store` are already set on every response.

### Accounts

- **Linked by `(issuer, subject)` only.** Never by email or username. Those are attributes a user
  may be able to change at the provider, and matching on them would let someone take over the
  Trailog account of whoever holds that name or address.
- **The first sign-in auto-creates the account** (role `user`, no password). No invite is needed:
  admission is controlled at the provider, with Authentik's application bindings and policies,
  and optionally with `TRAILOG_OIDC_REQUIRED_GROUP`, which must be in the `groups` claim or the
  sign-in is refused and no account is created. The group is checked on every sign-in, not only
  the first, so removing someone from the group locks them out of new sign-ins.
- The username comes from `preferred_username`, else `name`, else `user`. Accents are dropped and
  any character outside `[A-Za-z0-9._-]` becomes `-`. If the name is taken (case-insensitively),
  `-2`, `-3` and so on are appended. The display name comes from `name`. Usernames are only labels
  for an identity-provider account. Nothing matches on them.
- **An existing local account is not linked automatically,** even when the names match. The
  provider user gets a new account (`alice-2`). To let a provider identity reach an existing
  account, an admin runs `link-identity --username alice --issuer <issuer> --subject <sub>` on the
  host. Authentik's default subject is a hash the admin cannot easily read. Setting the provider's
  *Subject mode* to the user's UUID makes the subject visible in Authentik's admin interface.
- A disabled Trailog account is refused (`account_disabled`), and the login code exchange checks
  again.
- Configuration: `TRAILOG_OIDC_ISSUER`, `TRAILOG_OIDC_CLIENT_ID` and `TRAILOG_OIDC_CLIENT_SECRET`
  (or its `_FILE` form) turn this on together. Setting only some of them is a startup error.
  Optional: `TRAILOG_OIDC_REQUIRED_GROUP`, `TRAILOG_OIDC_DISPLAY_NAME` (default "Single sign-on")
  and `TRAILOG_OIDC_SCOPES` (default `openid profile email`). The redirect URI is
  `TRAILOG_PUBLIC_URL` + `/api/v1/auth/oidc/callback`. The issuer must be https, apart from
  loopback http for tests. Password sign-in (`TRAILOG_PASSWORD_LOGIN`) is independent: either,
  both or neither may be on.

### Logging

Never logged: authorization codes, state, nonce, either PKCE verifier, ID or access tokens from
the provider, login codes, the client secret, or any claim except the Trailog user id. A failed
sign-in logs one of the stable error codes above. A provider failure logs the exception class,
never its message, because Nimbus messages can quote claim values. A test captures the logs at
DEBUG over successful and failing flows and searches them for every one of these values.

### Not done

- **Logout is Trailog-only.** It ends the Trailog session, not the Authentik session.
  RP-initiated logout can come later if it is wanted.
- No account linking or unlinking over HTTP, and no linking by any claim other than the subject.

## Consequences

- One new runtime dependency, `com.nimbusds:oauth2-oidc-sdk` (Apache 2.0), with
  `nimbus-jose-jwt`. These are the standard Java OIDC client libraries. The tests use an
  in-process fake provider built on the JDK's HTTP server and Nimbus, so there is no test-only
  dependency. The fake can break one property of the ID token at a time.
- Sign-in depends on the provider being up. Existing sessions do not, because refreshing never
  contacts the provider. A provider outage at startup does not stop the server.
- The mobile redirect is a custom scheme. Any app on the device can register that scheme and
  receive the login code, but without the PKCE verifier it cannot use it. A malicious app that
  starts its own flow gets a session only if the user completes a sign-in at the provider for
  it, which is the usual limit of custom-scheme redirects. Verified https App Links would close
  this, at the cost of hosting `assetlinks.json`.
- A changed *Subject mode* in Authentik changes every subject, so the next sign-in of each person
  creates a new account. Choose the mode before anyone signs in.
- The server must reach the issuer over TLS with a certificate the JVM trusts. A private CA needs
  a truststore mounted into the container.
