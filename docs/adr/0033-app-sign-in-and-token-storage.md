# 33. App sign-in to the user's Trailog server, and token storage

Date: 2026-12-24

## Status

Accepted

## Context

M3.3 syncs the phone with the user's own Trailog server. Before any sync the app has to sign in
to that server, hold a session, and keep it alive. The server side is in place: password sign-in
with rotating refresh tokens and reuse detection (ADR 0029), and sign-in through the operator's
identity provider, brokered by the server, with PKCE and a custom-scheme redirect for the app
(ADR 0030). This ADR covers the app's half. Sync itself is built on top of it separately.

The constraints come from CLAUDE.md: no third-party egress, tokens only as ciphertext under an
Android Keystore key, TLS only, no tokens or coordinates in
logs, and the app fully functional without an account.

## Decision

### HTTP client

- **Ktor client, OkHttp engine, kotlinx-serialization JSON.** Ktor is already the server's
  framework (ADR 0027) and is the same version line, so request and response handling reads the
  same on both ends. OkHttp is already in the APK through MapLibre. The engine is injected, and
  every client test runs against Ktor's `MockEngine`.
- Timeouts: 10 s connect, 30 s socket idle, 120 s per request (a sync upload of a long ride is a
  few megabytes over a mobile link; a call that needs longer sets its own).
- **No redirects are followed** by the client or the engine. An API response that redirects
  elsewhere is an error, never a reason to resend a request, perhaps carrying a token, to another
  host.
- **No logging plugin.** Bodies carry tokens and, with sync, coordinates.
- A fixed `User-Agent: Trailog Android`. The server's refresh grace window (ADR 0029) forgives a
  lost refresh response only when the retry has the same user agent, so it must be stable.

### Egress: only the configured server

The app makes requests to exactly one host: the server URL the user typed. `ServerUrl` accepts
https only, with no user info, query or fragment, and normalises it. Every request is built from
it, and an authenticated request whose URL has been pointed at any other scheme, host or port is
refused before it is sent, so a token cannot be attached to a request for another host by
mistake. The identity-provider sign-in opens a Custom Tab at the same server's
`/api/v1/auth/oidc/start`; the server then sends the browser to the operator's own identity
provider. The app never contacts the provider itself.

### Token storage

- Tokens are encrypted with a **non-exportable AES-256-GCM key generated in the Android
  Keystore** (`KeyGenParameterSpec`, encrypt and decrypt, GCM, no padding, randomised encryption
  required). The key material never enters the app's memory; the Keystore does the encryption.
  Each write gets a fresh 96-bit IV chosen by the Keystore, stored in front of the ciphertext.
  **Only ciphertext is persisted**, base64 in an ordinary SharedPreferences file. Never
  plaintext in SharedPreferences, DataStore or a file, and never Room. CLAUDE.md's "Tokens and
  sessions" rule was changed to say exactly this.
- **Why not `androidx.security:security-crypto`** (EncryptedSharedPreferences), which CLAUDE.md
  originally named: the whole library is deprecated upstream (1.1.0 deprecates every API) and will
  not receive fixes. It also brought Tink and a known class of start-up crashes when its keyset
  and the Keystore key fall out of step. What it gave us — a Keystore-held key and AES-GCM — is a
  few dozen lines on the platform API with no dependency, and the failure handling is ours to
  decide.
- Storage sits behind a `TokenStore` interface; the cipher behind a `SecretCipher` interface, so
  the failure paths are tested with a software cipher.
- The pair is stored as **one value**, written with `commit()`, so a crash cannot leave a new
  access token beside an old refresh token, and a rotated refresh token is on disk before it is
  relied on.
- **Failure means signed out, never a crash.** A value that will not decrypt (the key was
  permanently invalidated or lost, the bytes are corrupt or tampered with) is deleted and read as
  absent; at startup an account without readable tokens becomes signed out with a "session ended"
  notice. A failed encryption discards the key and retries once with a new one; if that fails,
  nothing is stored, a fresh sign-in is reported as a storage error (and its session logged out
  on the server), and a refreshed pair that cannot be stored ends the session. No exception
  message, plaintext or ciphertext is logged.
- The server URL and the account shown on screen (`/me`) are not secrets and live in ordinary
  SharedPreferences. Backup is off for the whole app (`allowBackup="false"`).

### Refresh

- An authenticated call that gets a 401 refreshes once and retries once.
- **Refresh is single-flight.** A mutex serialises every change to the stored tokens. A caller
  that gets the lock and finds the stored access token already differs from the one its request
  used takes the stored pair instead of refreshing. Without this, two concurrent 401s would spend
  the same refresh token twice, and the server would treat the second as reuse and revoke the
  session. Sign-in and sign-out take the same lock, so a refresh finishing after a sign-out cannot
  write the old session back.
- A refresh the server refuses (`401 invalid_token`: expired, revoked, reuse detected) clears the
  tokens and the account, and the app moves to signed out with a "session ended" notice. A refresh
  that fails to reach the server keeps the tokens: offline is not signed out.

### Browser sign-in (OIDC)

- PKCE S256: the verifier is 32 random bytes, base64url (43 characters); the state is 16 random
  bytes. Both from `SecureRandom`.
- **Where the verifier lives during the sign-in.** The user leaves the app for the browser, and the
  system may kill the process while they are at the identity provider. In-memory state, or a
  ViewModel's `SavedStateHandle`, ties the redirect to one Activity instance surviving; the latter
  is also written to disk by the system unencrypted. So the verifier, state, server and start time
  are kept in the same encrypted store as the tokens: the verifier is the secret that turns a
  login code into a session, so it gets a token's protection. It is single-use (deleted when the
  redirect is handled, or on cancel) and valid for 10 minutes, matching the server's state
  lifetime.
- **Redirect URIs per build type.** The scheme is the application id, from the manifest
  placeholder `${applicationId}`: `io.github.martinzitka.trailog:/oauth2redirect` for release and
  `io.github.martinzitka.trailog.debug:/oauth2redirect` for debug. These are exactly the two the
  server allows (ADR 0030), and each build receives only its own.
- The redirect lands in a small invisible activity that hands the URI to the session and brings
  `MainActivity` back with `CLEAR_TOP | SINGLE_TOP`, closing the Custom Tab. `MainActivity`'s
  launch mode is unchanged. That activity is exported, so any app can send it a URI; a redirect
  whose state does not match the pending sign-in is ignored without touching anything, and a
  login code is useless without the verifier.
- Error codes on the redirect are shown only if they are one of the server's short codes; anything
  else becomes a generic failure. No provider text reaches the screen.

### TLS

- `network_security_config.xml`: cleartext disabled for every host; trust anchors are the
  **system CAs only**. The server is expected to have a publicly trusted certificate (Let's
  Encrypt, or a Tailscale `ts.net` certificate).
- User-installed CAs are not trusted. Trusting them would let any CA installed for another
  purpose (a corporate proxy, a debugging tool) intercept the app's traffic, tokens included.
- A server behind a private CA is therefore unsupported for now. Supporting it would be a
  deliberate later decision, with its own ADR.
- A TLS failure is reported as its own error, saying a publicly trusted certificate is needed.

### Local-first

Nothing outside the Server account screen reads the account state. Recording, history, export
and import work identically signed in, signed out, or with a server that no longer exists.

## Consequences

- New `:app` dependencies: `ktor-client-core`, `ktor-client-okhttp`,
  `ktor-client-content-negotiation`, `ktor-serialization-kotlinx-json` (all Ktor 3.2.3, as on the
  server), `androidx.browser` 1.8.0, and `ktor-client-mock` for tests. No crypto library: the
  token encryption is the platform Keystore. Ktor brings kotlinx-coroutines 1.10 into the app.
- The app's own manifest now declares `INTERNET`, so the network dependency is explicit rather
  than left to whatever a library manifest merges in.
- Later API calls (sync) go through `ServerSession.authorized`, and inherit the token handling,
  the host check and the error model.
- `KeystoreSecretCipher` is not unit tested: Robolectric has no Android Keystore. It is a thin
  adapter; `EncryptedTokenStore` and its failure handling are tested over real SharedPreferences
  with a software AES-GCM cipher, and the session logic with an in-memory `TokenStore`.
- A lost refresh response outside the server's 10 s grace window leads to reuse detection on the
  next refresh and a sign-out. That is the server's policy working as designed; the user signs in
  again.
- The custom-scheme redirect has the limits ADR 0030 describes; verified App Links would need the
  server to host `assetlinks.json`.
