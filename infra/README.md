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

## Install from the published image

The steps above build the image from a clone. To run Trailog without cloning or building,
use the image published at `ghcr.io/martinzitka/trailog-server`
([ADR 0036](../docs/adr/0036-publish-server-image-to-ghcr.md)), for `linux/amd64` and
`linux/arm64`. This is also the way for runtimes that can only pull an image from a registry.

| Tag | What it is |
|---|---|
| `1.2.3` | one release, never changed. Pin this. |
| `1.2` | the newest `1.2.x` release |
| `latest` | the newest release |
| `main` | the newest development build. For testing, not for a server you rely on. |

Until the first release is tagged, only `main` exists: download the files from `main` too.

The files in [`install/`](install/) are all you need. Download them from the same release tag
you are going to run (replace `v1.2.3`), into a directory of their own:

```bash
mkdir trailog && cd trailog
base=https://raw.githubusercontent.com/martinzitka/trailog/v1.2.3/infra/install
curl -fsSLO "$base/docker-compose.yml"
curl -fsSL -o .env.example "$base/.env.example"
curl -fsSLO "$base/init-secrets.sh"
# Only for sign-in through an identity provider:
curl -fsSLO "$base/docker-compose.oidc.yml"
```

Then create the secrets, pick the version and start:

```bash
sh init-secrets.sh              # secrets/db_password and secrets/jwt_secret
cp .env.example .env            # set TRAILOG_VERSION=1.2.3, and the other settings
docker compose up -d
docker compose ps               # both services "healthy"
curl http://127.0.0.1:8080/health
```

`init-secrets.sh` generates the files with `openssl`, with the modes described in step 1 above,
and never overwrites one that exists. `TRAILOG_VERSION` has no default: the stack does not start
until it is set.

For sign-in through Authentik, run `sh init-secrets.sh --oidc` (it asks for the client secret),
set the `TRAILOG_OIDC_*` lines in `.env` and start with both files:

```bash
docker compose -f docker-compose.yml -f docker-compose.oidc.yml up -d
```

Everything else in this README applies with these files in place of `infra/docker-compose.yml`
and `infra/docker-compose.oidc.yml`, and `secrets/` in place of `infra/secrets/`.

**Updating** is changing the tag. Read the release notes, set the new `TRAILOG_VERSION` in
`.env`, then:

```bash
docker compose pull
docker compose up -d
```

The server applies any new database migrations at start. Migrations only go forward, so going
back to an older version after a newer one has started is not supported: take a backup before
updating. If a release changes the files in `install/`, its release notes say so; download them
again from the new tag.

To check that an image was built from this repository by its workflow:

```bash
gh attestation verify oci://ghcr.io/martinzitka/trailog-server:1.2.3 --owner martinzitka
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
   - *Grant types:* make sure **`authorization_code`** is among them. Trailog uses no other.
     Authentik 2026.11 gives a provider created through its API no grant types at all, and
     then refuses every sign-in.
   - *Signing Key:* **set one** (for example the built-in self-signed certificate, which gives
     RS256). Without a signing key Authentik signs ID tokens with HS256 using the client secret.
     Trailog refuses that. If the server has not loaded Authentik's discovery document since it
     started, it answers sign-in attempts with `503 idp_unavailable` and its log says why.
     Removing the signing key later, after someone has signed in, behaves differently. See
     "When Authentik is down or changed" below.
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

The issuer must be an `https` URL. Plain `http` is refused at startup, except for `localhost`,
`127.0.0.1` and `[::1]`, which only tests use.

If Authentik sits behind a reverse proxy that terminates TLS, the proxy must send
`X-Forwarded-Proto: https` to Authentik. Without that header, Authentik builds the URLs in its
discovery document from the plain-HTTP request it receives, so they start with `http://`. The
`issuer` there then does not match the configured one, and Trailog rejects the document. Open the
discovery URL above in a browser and check that every URL in it starts with `https://`.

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
trusted certificate (for example from Let's Encrypt) works as is. A private CA needs a truststore,
as described next.

### Authentik with a private CA

Put the CA certificate (PEM) in `infra/local/`, which is gitignored, and build a PKCS12
truststore from it with the `keytool` in the server's base image:

```bash
mkdir -p infra/local
cp /path/to/home-ca.pem infra/local/home-ca.pem
docker run --rm -v "$PWD/infra/local:/work" eclipse-temurin:17-jre-noble \
  keytool -importcert -noprompt -alias home-ca -file /work/home-ca.pem \
    -keystore /work/truststore.p12 -storetype PKCS12 -storepass changeit
chmod 0444 infra/local/truststore.p12
```

The store password protects only the integrity of public certificates, not a secret, so the
JDK's conventional `changeit` is fine. The file must be readable by UID 10001 inside the
container, hence `0444`.

Then write `infra/local/docker-compose.truststore.yml`:

```yaml
services:
  server:
    environment:
      JAVA_TOOL_OPTIONS: >-
        -Djavax.net.ssl.trustStore=/opt/trailog/truststore.p12
        -Djavax.net.ssl.trustStoreType=PKCS12
        -Djavax.net.ssl.trustStorePassword=changeit
    volumes:
      - ./local/truststore.p12:/opt/trailog/truststore.p12:ro
```

Compose resolves `./local/…` against the directory of the first file given, `infra/`. Add the file
as a third layer:

```bash
docker compose -f infra/docker-compose.yml -f infra/docker-compose.oidc.yml \
  -f infra/local/docker-compose.truststore.yml up -d --build
```

This truststore **replaces** the JDK's default list of public CAs. That is fine, because the
identity provider is the only host Trailog connects to. The JVM prints
`Picked up JAVA_TOOL_OPTIONS: …` at every start. That line is expected.

### When Authentik is down or changed

Server startup does not contact Authentik, so the server starts even when Authentik is down. The
first sign-in attempt loads Authentik's discovery document, and the server keeps a copy of it:

- **Before the first successful load,** sign-in attempts answer `503 idp_unavailable` until
  Authentik is reachable. The server log says what failed.
- **After that,** the server refreshes its copy every hour. If a refresh fails, the server keeps
  using the old copy, without a time limit. So during an outage, the server does not answer
  `503`. It sends people to Authentik, and their browsers show a connection error there.
  Sign-in works again once Authentik is back. The server log has a warning at each failed
  refresh.
- **If the provider's signing key is removed** after the server has loaded the discovery
  document, sign-ins come back to the app or the web page with `error=idp_error`, not `503`.
  Set a signing key again, then restart the server
  (`docker compose -f infra/docker-compose.yml restart server`) so it loads fresh discovery and
  keys.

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

Both stacks publish the server on `127.0.0.1` only. To reach it from other machines, put it
behind a TLS-terminating reverse proxy as described in
[`docs/deployment.md`](../docs/deployment.md), which also covers `TRAILOG_TRUSTED_PROXIES`, an
external PostgreSQL and backups. Until then:

- Keep the server on `127.0.0.1`. Do not change the published address to reach it from other
  machines.
- Backups that leave the machine must be encrypted client-side (Restic or Borg). An unencrypted
  copy of `db-data` in someone else's storage is third-party sharing.

See "Deployment guidance" in [`CLAUDE.md`](../CLAUDE.md): full-disk encryption on the host, VPN
or Tailscale access rather than public exposure, and a backup *and restore* that has been tested.
