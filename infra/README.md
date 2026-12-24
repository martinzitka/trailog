# Running the server

`docker-compose.yml` runs the Trailog server and its PostgreSQL + PostGIS database. It is the
minimal base for a deployment: one secret, a named volume for the data, and the server reachable
from the host machine only.

Map tiles are separate: see [`tiles/README.md`](tiles/README.md).

| Service | Image | Reachable at |
|---|---|---|
| `db` | `postgis/postgis:17-3.5` | the compose network only, no host port |
| `server` | built from [`server/Dockerfile`](../server/Dockerfile) | `http://127.0.0.1:8080` |

Requires Docker with Compose v2. Commands below run from the repository root.

## 1. Create the secrets

There is no default password and no default signing key. Without these files the stack does not
start.

```bash
openssl rand -base64 32 > infra/secrets/db_password
openssl rand -base64 48 > infra/secrets/jwt_secret
chmod 0444 infra/secrets/db_password infra/secrets/jwt_secret
chmod 0700 infra/secrets
```

`jwt_secret` signs access tokens. Replacing it signs every user out, nothing worse.

Everything in `infra/secrets/` except its README is gitignored. Check that `git status` never
lists a file there.

The file must be readable inside both containers, which run as different users (`postgres` in
`db`, UID 10001 in `server`). Compose bind-mounts it with the host's permissions, hence `0444`
on the file. The `0700` on the directory keeps other users on the host from reaching it.

The password is applied **once**, when `db` first initialises its empty volume. Changing the
file later does not change the database password; it only makes the server fail to log in.

## 2. Start

```bash
docker compose -f infra/docker-compose.yml up -d --build
```

The first build downloads Gradle and the server's dependencies and takes a few minutes. The
server starts once `db` reports healthy, then applies any pending Flyway migrations before it
accepts requests.

Optional settings (the published port and the CORS allowlist) go in `infra/.env`. Copy
[`.env.example`](.env.example) to start. Secrets never go there.

## 3. Check

```bash
docker compose -f infra/docker-compose.yml ps        # both services "healthy"
curl http://127.0.0.1:8080/health                      # {"status":"ok"}
docker compose -f infra/docker-compose.yml logs server
```

`/health` checks the database as well, so `{"status":"ok"}` means the server can serve. On a
fresh volume the server log shows Flyway applying the schema:

```
Migrating schema "public" to version "1 - foundation"
```

## Sign in with Authentik

Optional. Trailog can sign people in through an OpenID Connect identity provider. These steps
use Authentik; any standards-compliant provider works the same way. The design is in
[ADR 0030](../docs/adr/0030-sign-in-through-an-identity-provider.md). In short, Trailog is a
confidential client of your Authentik. After a successful sign-in it issues its own tokens, as
for a password sign-in. The first sign-in of a new person creates their Trailog account
automatically. Without this configuration, Trailog never contacts an identity provider.

### In Authentik

1. **Applications → Providers → Create → OAuth2/OpenID Provider.**
   - *Client type:* **Confidential.** Note the *Client ID* and *Client Secret*.
   - *Redirect URIs:* **Strict**, exactly `<TRAILOG_PUBLIC_URL>/api/v1/auth/oidc/callback`,
     for example `https://trailog.example.org/api/v1/auth/oidc/callback`.
   - *Signing Key:* **set one** (for example the built-in self-signed certificate, which gives
     RS256). Without a signing key Authentik signs ID tokens with HS256 using the client secret.
     Trailog refuses that and answers sign-in attempts with `503 idp_unavailable`; its log says
     why.
   - *Scopes:* the default `openid`, `profile` and `email` mappings. Authentik's default
     `profile` mapping includes the `groups` claim, which `TRAILOG_OIDC_REQUIRED_GROUP` reads.
   - *Subject mode:* decide before anyone signs in, because changing it later changes everyone's
     subject, and their next sign-in creates a new account. "Based on the User's UUID" keeps
     subjects stable and visible in Authentik's admin interface, which `link-identity` (below)
     needs.
2. **Applications → Applications → Create**, bound to that provider. Its slug is part of the
   issuer URL.
3. **Decide who may sign in.** Bind users, groups or policies to the application in Authentik,
   or set `TRAILOG_OIDC_REQUIRED_GROUP` to a group name, or both. Anyone admitted gets a Trailog
   account on their first sign-in.

The issuer is `https://<your authentik>/application/o/<application slug>/`, **with the trailing
slash**. It must match the `issuer` in
`https://<your authentik>/application/o/<application slug>/.well-known/openid-configuration`
exactly.

### In Trailog

```bash
# The client secret is a file secret, like the others.
printf '%s' '<client secret from Authentik>' > infra/secrets/oidc_client_secret
chmod 0444 infra/secrets/oidc_client_secret
```

In `infra/.env`:

```
TRAILOG_PUBLIC_URL=https://trailog.example.org
TRAILOG_OIDC_ISSUER=https://auth.example.org/application/o/trailog/
TRAILOG_OIDC_CLIENT_ID=<client id from Authentik>
# Optional:
TRAILOG_OIDC_REQUIRED_GROUP=trailog-users
TRAILOG_OIDC_DISPLAY_NAME=Authentik
# TRAILOG_OIDC_SCOPES defaults to "openid profile email".
# Turn password sign-in off once everyone uses Authentik:
TRAILOG_PASSWORD_LOGIN=false
```

Then start the stack with the OIDC overlay:

```bash
docker compose -f infra/docker-compose.yml -f infra/docker-compose.oidc.yml up -d --build
curl http://127.0.0.1:8080/api/v1/auth/methods   # {"password":false,"oidc":{"displayName":"Authentik"}}
```

The overlay adds the `oidc_client_secret` secret and the `TRAILOG_OIDC_*` variables. The base
file alone starts without them, with password sign-in only. Setting the issuer, client ID or
secret without the others is a startup error, not a silently disabled feature.

The server container must reach the issuer URL, and trust its TLS certificate. A publicly
trusted certificate (for example from Let's Encrypt) works as is. A private CA needs a truststore
mounted into the container. Server startup does not contact Authentik, so the server starts even
when Authentik is down. Sign-in attempts then answer `503 idp_unavailable` until it is back.

### Accounts

- Accounts are linked to the Authentik user's **subject**, never to the username or email. A new
  person gets an account named after their Authentik username, with `-2`, `-3`, … appended if
  that name is already taken.
- **An existing Trailog account is not linked automatically**, even if the usernames match. To
  let an Authentik user sign in to an account that already exists (say the admin you created
  with `create-user`), link it before that person signs in through Authentik:

  ```bash
  docker compose -f infra/docker-compose.yml exec server \
    /opt/trailog/bin/server link-identity --username alice \
      --issuer https://auth.example.org/application/o/trailog/ --subject <subject>
  ```

  With the "Based on the User's UUID" subject mode, the subject is the user's UUID from
  Authentik's admin interface.
- `disable-user` blocks Authentik sign-in too. Signing out of Trailog does not sign you out of
  Authentik.

## Stop, update, remove

```bash
docker compose -f infra/docker-compose.yml down                 # stop; data is kept
docker compose -f infra/docker-compose.yml up -d --build        # rebuild after pulling changes
docker compose -f infra/docker-compose.yml down -v              # stop AND DELETE all data
```

`down -v` removes the `db-data` volume, which holds every user's activities. There is no undo.

## Building the image alone

```bash
docker build -f server/Dockerfile -t trailog-server .
```

The build context is the repository root, but [`.dockerignore`](../.dockerignore) lets in only
the Gradle wrapper and build scripts, `core/` and `server/`. The build passes
`-Ptrailog.serverOnly=true`, which makes `settings.gradle.kts` include only `:core` and
`:server`, so no Android SDK is needed. The default build is unaffected.

The image runs as an unprivileged user and its health check calls `/health` with the `curl`
that the Eclipse Temurin base image ships.

## Not covered yet

This stack is deliberately not ready for the public internet. **M3.5** adds the deployment
guide: TLS, a reverse proxy, exposure beyond the host, and backups. Until then:

- Keep the server on `127.0.0.1`. Do not change the published address to reach it from other
  machines.
- Backups that leave the machine must be encrypted client-side (Restic or Borg). An unencrypted
  copy of `db-data` in someone else's storage is third-party sharing.

See "Deployment guidance" in [`CLAUDE.md`](../CLAUDE.md): full-disk encryption on the host, VPN
or Tailscale access rather than public exposure, and a backup *and restore* that has been tested.
