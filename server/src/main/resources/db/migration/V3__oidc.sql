-- M3.2 sign-in through an OpenID Connect identity provider (ADR 0030). Forward-only.

-- Sessions can now also be established through the identity provider.
ALTER TABLE auth_sessions DROP CONSTRAINT auth_sessions_method_check;
ALTER TABLE auth_sessions ADD CONSTRAINT auth_sessions_method_check CHECK (method IN ('password', 'oidc'));

-- A sign-in in progress at the identity provider: one row per redirect to it, consumed (deleted)
-- by the callback, so a state value works once. Lives for minutes. Only the state's SHA-256 is
-- stored; the nonce and the PKCE verifier for the provider leg must be kept as they are, because
-- the callback has to present them.
CREATE TABLE oidc_states (
    state_hash     bytea       PRIMARY KEY CHECK (length(state_hash) = 32),
    nonce          text        NOT NULL CHECK (length(nonce) BETWEEN 1 AND 128),
    code_verifier  text        NOT NULL CHECK (length(code_verifier) BETWEEN 43 AND 128),
    -- Where the result goes: the Trailog client that started the sign-in.
    client_type    text        NOT NULL CHECK (client_type IN ('web', 'mobile')),
    redirect_uri   text        NOT NULL CHECK (length(redirect_uri) BETWEEN 1 AND 512),
    client_state   text        CHECK (length(client_state) BETWEEN 1 AND 128),
    -- The client's own PKCE challenge (S256), carried over to the login code.
    code_challenge text        NOT NULL CHECK (length(code_challenge) = 43),
    created_at     timestamptz NOT NULL DEFAULT now(),
    expires_at     timestamptz NOT NULL
);

CREATE INDEX oidc_states_expires ON oidc_states (expires_at);

-- A one-time code handed to the client after a successful provider sign-in, exchanged for a
-- Trailog session. Bound to one user, one client type and the client's PKCE challenge; single
-- use (deleted on the first exchange attempt) and valid for a minute. Only its SHA-256 is stored.
CREATE TABLE oidc_login_codes (
    code_hash      bytea       PRIMARY KEY CHECK (length(code_hash) = 32),
    user_id        uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    client_type    text        NOT NULL CHECK (client_type IN ('web', 'mobile')),
    code_challenge text        NOT NULL CHECK (length(code_challenge) = 43),
    created_at     timestamptz NOT NULL DEFAULT now(),
    expires_at     timestamptz NOT NULL
);

CREATE INDEX oidc_login_codes_expires ON oidc_login_codes (expires_at);
CREATE INDEX oidc_login_codes_user ON oidc_login_codes (user_id);
