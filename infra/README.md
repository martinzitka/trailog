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
