-- M3.2 local authentication (ADR 0029). Forward-only.

-- A sign-in. One session is one refresh-token family: every rotation stays in the session, and
-- revoking the session kills the whole family. Access tokens name their session and are refused
-- once it is revoked or expired, so a logout takes effect immediately, not in 15 minutes.
CREATE TABLE auth_sessions (
    id            uuid        PRIMARY KEY,
    user_id       uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    client_type   text        NOT NULL CHECK (client_type IN ('web', 'mobile')),
    -- How the session was established. 'oidc' arrives with the identity-provider work.
    method        text        NOT NULL CHECK (method IN ('password')),
    user_agent    text        CHECK (length(user_agent) <= 256),
    created_at    timestamptz NOT NULL DEFAULT now(),
    last_used_at  timestamptz NOT NULL DEFAULT now(),
    -- Absolute lifetime: no amount of refreshing extends a session past this.
    expires_at    timestamptz NOT NULL,
    revoked_at    timestamptz,
    revoke_reason text        CHECK (revoke_reason IN ('logout', 'revoked', 'reuse', 'password_changed', 'disabled'))
);

CREATE INDEX auth_sessions_user ON auth_sessions (user_id);

-- Refresh tokens are opaque random values. Only their SHA-256 is stored: a database dump
-- yields no usable token.
CREATE TABLE refresh_tokens (
    token_hash  bytea       PRIMARY KEY CHECK (length(token_hash) = 32),
    session_id  uuid        NOT NULL REFERENCES auth_sessions (id) ON DELETE CASCADE,
    user_id     uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_at  timestamptz NOT NULL DEFAULT now(),
    -- Idle lifetime: a refresh token not used by then is dead even if its session is not.
    expires_at  timestamptz NOT NULL,
    -- Set when rotated. Presenting a token that has a used_at is reuse (subject to the short
    -- grace window in ADR 0029) and revokes the session.
    used_at     timestamptz,
    replaced_by bytea
);

CREATE INDEX refresh_tokens_session ON refresh_tokens (session_id);

-- Single-use invite codes, issued by an admin. Only the code's SHA-256 is stored.
CREATE TABLE invites (
    id         uuid        PRIMARY KEY,
    code_hash  bytea       NOT NULL UNIQUE CHECK (length(code_hash) = 32),
    created_by uuid        REFERENCES users (id) ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    used_at    timestamptz,
    used_by    uuid        REFERENCES users (id) ON DELETE SET NULL
);

-- Failed sign-in bookkeeping for progressive backoff. The key is a SHA-256 of the normalised
-- username, so the table holds no usernames for accounts that do not exist.
CREATE TABLE login_throttle (
    key_hash     bytea       PRIMARY KEY CHECK (length(key_hash) = 32),
    failures     integer     NOT NULL DEFAULT 0,
    locked_until timestamptz,
    updated_at   timestamptz NOT NULL DEFAULT now()
);

-- Second factors. Present so TOTP can be added without reshaping anything; nothing writes here
-- until TOTP MFA is built (backlog). The secret is stored encrypted by the server.
CREATE TABLE mfa_factors (
    id                uuid        PRIMARY KEY,
    user_id           uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    type              text        NOT NULL CHECK (type IN ('totp')),
    secret_encrypted  bytea       NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT now(),
    confirmed_at      timestamptz,
    -- The last TOTP time step accepted, so a code cannot be replayed within its window.
    last_used_step    bigint
);

CREATE INDEX mfa_factors_user ON mfa_factors (user_id);
