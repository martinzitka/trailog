# Deploying the Trailog server

This guide covers running the server for real: behind a TLS-terminating reverse proxy, with
backups. It applies to two setups:

- **The Docker Compose stack** in [`infra/`](../infra/), which runs the server and its own
  PostgreSQL. [`infra/README.md`](../infra/README.md) is the quick start; this guide adds what
  that file leaves out.
- **Any OCI runtime with an external PostgreSQL**: Podman, Incus OCI containers, Kubernetes, or
  anything else that runs an image and passes it environment variables. The database is one you
  run and administer yourself.

The server is one stateless container. Everything it keeps is in PostgreSQL, so the database is
what you back up.

Contents: [Exposure](#exposure) · [The image](#the-image) · [Configuration](#configuration) ·
[The database](#the-database) · [The reverse proxy](#the-reverse-proxy) ·
[Health check](#health-check) · [Accounts](#accounts) · [Backups](#backups) ·
[Upgrading](#upgrading)

## Exposure

Prefer not to put Trailog on the public internet. The server holds everyone's location history.
The safer setup keeps it reachable only over a VPN (WireGuard, Tailscale or similar) or on your
home network, with the reverse proxy listening only there. The phone still needs a publicly
trusted certificate, see [TLS](#tls), but that needs a public DNS name, not a public server.

If you do expose it publicly, know what you take on:

- Sign-in is the only barrier. It is rate-limited per client address and backs off per username
  ([ADR 0029](adr/0029-local-authentication.md)). Use long, unique passwords, or an identity
  provider with MFA ([ADR 0030](adr/0030-sign-in-through-an-identity-provider.md)) and
  `TRAILOG_PASSWORD_LOGIN=false`.
- Configure [trusted proxies](#trailog_trusted_proxies). Without them the rate limit sees only
  the proxy's address, and one person's failed sign-ins lock everyone out.
- Keep the host patched and pin image versions you have read the release notes for.

Whatever the exposure, follow the host guidance in [`CLAUDE.md`](../CLAUDE.md) ("Deployment
guidance"): full-disk encryption on the host, and a backup that has been restored at least once.

## The image

```
ghcr.io/martinzitka/trailog-server:<tag>
```

| Tag | Meaning |
|---|---|
| `X.Y.Z` | One release. **Pin this in production.** |
| `X.Y` | The latest patch release of `X.Y`. |
| `latest` | The latest release. |
| `main` | The current development branch. For testing only. |

Pin a full `X.Y.Z` and upgrade deliberately ([Upgrading](#upgrading)). A newer image migrates
the database forward on start, and an older image cannot run against the migrated schema. A
floating tag can therefore make an irreversible change behind your back.

Image facts the runtime needs:

- Runs as UID/GID **10001**, unprivileged. It writes nothing but `/tmp`, so a read-only root
  filesystem with a tmpfs on `/tmp` works (the Compose stack does this).
- Listens on **8080** (`TRAILOG_PORT`), plain HTTP. TLS is the proxy's job.
- The entrypoint is `/opt/trailog/bin/server`. With no arguments it serves. With arguments it
  runs an [admin command](#accounts).
- A `HEALTHCHECK` calls `/health` with `curl`. Runtimes that ignore Docker health checks
  (Kubernetes, Incus) need their own probe: see [Health check](#health-check).

The Compose stack in `infra/` runs this same image, or builds it from source;
`infra/README.md` has the details.

## Configuration

All configuration is environment variables. **Every variable `X` can be given as `X_FILE`
instead**, a path to a file whose contents (trailing whitespace trimmed) are the value. Use
`_FILE` for secrets so they never appear in the environment, `docker inspect` or a process list.
If both are set, `X` wins. A missing required variable or an invalid value stops the server at
startup with a message naming the variable.

### Required

| Variable | Value |
|---|---|
| `TRAILOG_DB_URL` | JDBC URL of the database, e.g. `jdbc:postgresql://db.example.org:5432/trailog`. Add `?sslmode=verify-full&sslrootcert=/path/to/ca.crt` when the database is on another machine (mount the CA certificate into the container). |
| `TRAILOG_DB_USER` | The database login (see [The database](#the-database)). |
| `TRAILOG_DB_PASSWORD` | Its password. **Use `TRAILOG_DB_PASSWORD_FILE`.** |
| `TRAILOG_JWT_SECRET` | Key that signs access tokens, at least 32 bytes. Generate it: `openssl rand -base64 48`. Changing it signs everyone out, nothing worse. **Use `TRAILOG_JWT_SECRET_FILE`.** |
| `TRAILOG_PUBLIC_URL` | The origin clients use, `https://` + host [+ port], no path and no trailing slash: `https://trailog.example.org`. It is the tokens' issuer and audience, and the base of the identity-provider callback URL, so changing it signs everyone out. |

The server builds every URL it hands out from `TRAILOG_PUBLIC_URL`. It never reads
`X-Forwarded-Proto` or `X-Forwarded-Host`, so the proxy does not need to send them.

### Optional

| Variable | Default | Value |
|---|---|---|
| `TRAILOG_HOST` | `0.0.0.0` | Address to listen on. |
| `TRAILOG_PORT` | `8080` | Port to listen on. |
| `TRAILOG_DB_POOL_SIZE` | `10` | Maximum database connections. |
| `TRAILOG_TRUSTED_PROXIES` | empty | See below. |
| `TRAILOG_CORS_ORIGINS` | empty | Exact browser origins (`scheme://host[:port]`) allowed to call the API cross-origin, comma-separated. Empty allows none. The Android app does not need it; only a web frontend served from another origin does. |
| `TRAILOG_PASSWORD_LOGIN` | `true` | `true` or `false`. Whether username and password sign-in (and invite registration) is offered. Turn it off once everyone signs in through an identity provider. |

#### `TRAILOG_TRUSTED_PROXIES`

The reverse proxies whose `X-Forwarded-For` header the server believes: comma-separated IPv4 and
IPv6 addresses and CIDR ranges.

```
TRAILOG_TRUSTED_PROXIES=192.0.2.10
TRAILOG_TRUSTED_PROXIES=192.0.2.10, 2001:db8::10
TRAILOG_TRUSTED_PROXIES=198.51.100.0/24, 2001:db8:1::/48
```

- **Empty (the default) trusts nothing.** The client address is the TCP peer's, and
  `X-Forwarded-For` is ignored. Right when clients connect to the server directly; wrong behind a
  proxy, where every request then shares one rate-limit bucket.
- When the peer is in the list, the server reads `X-Forwarded-For` **from the right**, skips
  entries that are themselves trusted proxies, and takes the first one that is not. Entries
  further left are never read, because a client can write anything there. A request from a peer
  not in the list cannot choose its address, whatever header it sends.
- Use the address the proxy **connects from**, as the server sees it. With a proxy on the same
  host, that may be loopback (`127.0.0.1`, `::1`), a container network's gateway, or the proxy
  container's address, not the host's public address. Keep the list as narrow as possible; a
  range that includes clients lets those clients set their own address.
- A host name, a malformed entry, a range with host bits set (`192.0.2.1/24`) or a `/0` range is a
  startup error naming the entry.

The client address is used only as the rate-limit key on `/api/v1/auth/*`; it is not logged or
stored. The design is in [ADR 0037](adr/0037-client-address-behind-a-reverse-proxy.md).

#### Sign-in through an identity provider

Optional. Set all three of the first group, or none; a partial set is a startup error.
[`infra/README.md`](../infra/README.md) ("Sign in with Authentik") walks through a provider's
side.

| Variable | Default | Value |
|---|---|---|
| `TRAILOG_OIDC_ISSUER` | | The issuer exactly as the provider publishes it in its discovery document, trailing slash included. `https` only. |
| `TRAILOG_OIDC_CLIENT_ID` | | The confidential client's ID. |
| `TRAILOG_OIDC_CLIENT_SECRET` | | Its secret. **Use `TRAILOG_OIDC_CLIENT_SECRET_FILE`.** |
| `TRAILOG_OIDC_REQUIRED_GROUP` | none | If set, the `groups` claim must contain it. |
| `TRAILOG_OIDC_DISPLAY_NAME` | `Single sign-on` | The sign-in button's label, 1 to 64 characters. |
| `TRAILOG_OIDC_SCOPES` | `openid profile email` | Space- or comma-separated; must include `openid`. |

The provider's redirect URI is `<TRAILOG_PUBLIC_URL>/api/v1/auth/oidc/callback`. The server
contacts the issuer from inside its container, so it must be able to reach it and trust its
certificate; a private CA needs a truststore (`infra/README.md` has the steps).

## The database

### With the Compose stack

The stack's `db` service runs `postgis/postgis:17-3.5` with the extension available and a login
that owns the database. Nothing to do; skip to [The reverse proxy](#the-reverse-proxy).

### An external PostgreSQL

The server needs:

- **PostgreSQL with PostGIS.** The tests run against PostgreSQL 17 with PostGIS 3.5; use those or
  newer. Install the PostGIS package matching the server's major version, e.g.
  `postgresql-17-postgis-3` on Debian and Ubuntu.
- **One database, owned by one ordinary login.** Not a superuser. The server creates and migrates
  its own schema (Flyway) on every start, so the login must own the database; it needs no other
  privileges.
- **The PostGIS extension, created by a superuser before the first start.** PostGIS is not a
  trusted extension, so its owner-but-not-superuser login cannot create it. The first migration
  runs `CREATE EXTENSION IF NOT EXISTS postgis`, which is then a no-op.

As a superuser (`psql -U postgres`):

```sql
CREATE ROLE trailog LOGIN PASSWORD '<generated password>';
CREATE DATABASE trailog OWNER trailog;
\connect trailog
CREATE EXTENSION postgis;
```

Generate the password (`openssl rand -base64 32`), and give it to the server as a file through
`TRAILOG_DB_PASSWORD_FILE`.

If the extension is missing, the server stops at startup and says so:

```
The PostGIS extension is missing from database 'trailog' and 'trailog' is not a superuser, so it
cannot create it. As a superuser, connect to 'trailog' and run CREATE EXTENSION postgis; ...
```

Allow the login in `pg_hba.conf` from the server's address only, with SCRAM, and over TLS when
the database is on another machine:

```
# TYPE    DATABASE  USER     ADDRESS          METHOD
hostssl   trailog   trailog  192.0.2.20/32    scram-sha-256
```

Then `SELECT pg_reload_conf();`. `listen_addresses` must include an address the server can
reach. Do not expose PostgreSQL beyond the network the server runs on.

Upgrading PostGIS later (`ALTER EXTENSION postgis UPDATE;`) is also a superuser's job.

## The reverse proxy

The proxy terminates TLS and forwards plain HTTP to the server on port 8080. Requirements:

- **HTTPS only.** Do not serve the API over plain HTTP; redirect it. The web refresh cookie is
  `Secure` and `__Host-` prefixed, and the server sends HSTS.
- **Pass `X-Forwarded-For`**, and list the proxy in `TRAILOG_TRUSTED_PROXIES`.
- **A request body limit of at least 64 MiB.** The sync upload of one activity is capped at
  64 MiB by the server; a proxy with a smaller limit breaks syncing long recordings. Caddy has no
  limit by default; nginx's default is 1 MiB (`client_max_body_size`).
- Generous timeouts for uploads from slow mobile connections (minutes, not seconds).

### TLS

The Android app trusts **system CAs only**, not user-installed ones, so the certificate must be
**publicly trusted**: Let's Encrypt or another public CA. A self-signed certificate or a private
CA does not work.

A server reachable only over a VPN can still get one: give it a public DNS name and use the ACME
DNS-01 challenge, which proves control of the domain without any inbound connection. Caddy
supports it through DNS provider modules.

### Caddy

A minimal `Caddyfile`, with Caddy on the same host and the server published on loopback port
8080 (as in the Compose stack):

```caddyfile
trailog.example.org {
	reverse_proxy 127.0.0.1:8080
}
```

Caddy obtains and renews the certificate, redirects HTTP to HTTPS, sets `X-Forwarded-For`, and
applies no body size limit. It also ignores an `X-Forwarded-For` the client sends, unless you
configure its own `trusted_proxies`. With this setup the server sees Caddy connecting from the
host: `TRAILOG_TRUSTED_PROXIES=127.0.0.1, ::1` when Trailog runs directly on the host or in a
container with host networking. With the Compose stack's published port, the connection typically reaches
the container from the Compose network's gateway instead. `docker network inspect trailog_default`
shows it: trust the `Gateway` address, or the network's whole `Subnet`, on which only the stack's
own containers live. Rootless runtimes (Podman, rootless Docker) may present yet another
address; their documentation says which.

If Caddy runs in a container or on another machine, trust the address Caddy connects from.

### Other proxies

Any proxy works if it meets the requirements above. For nginx, the essentials in the `server`
block are:

```nginx
client_max_body_size 80m;
proxy_read_timeout   300s;
proxy_send_timeout   300s;
location / {
    proxy_pass       http://127.0.0.1:8080;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
}
```

## Health check

`GET /health` returns `200 {"status":"ok"}` when the server is up **and** its database answers,
and `503 {"status":"unavailable"}` otherwise. It needs no credentials and is not logged. Use it as the container's
liveness or readiness probe (Kubernetes `httpGet` on port 8080, or your runtime's equivalent).
The first start runs migrations before listening, so allow a start period of a minute.

From outside, `https://trailog.example.org/health` checks the whole path through the proxy.

## Accounts

The first account is created on the command line; there is no default administrator. The admin
CLI is the same binary as the server: run it with a command instead of no arguments.

```
/opt/trailog/bin/server create-user --username alice --admin
/opt/trailog/bin/server create-invite --days 7
/opt/trailog/bin/server set-password --username alice
/opt/trailog/bin/server disable-user --username alice
/opt/trailog/bin/server enable-user  --username alice
/opt/trailog/bin/server link-identity --username alice --issuer <url> --subject <sub>
/opt/trailog/bin/server help
```

`help` prints the full usage. Commands read only `TRAILOG_DB_URL`, `TRAILOG_DB_USER` and
`TRAILOG_DB_PASSWORD` (or the `_FILE` variants), apply pending migrations, and exit 0 on
success. A password is asked twice on a terminal, not echoed; without a terminal it is read from
the first line of stdin.

Run them inside the running container, which already has the database settings, with an
interactive terminal so the password prompt works:

```bash
docker compose -f infra/docker-compose.yml exec server /opt/trailog/bin/server create-user --username alice --admin
podman exec -it trailog /opt/trailog/bin/server create-user --username alice --admin
kubectl exec -it deploy/trailog -- /opt/trailog/bin/server create-user --username alice --admin
```

Or start a one-off container from the same image with the same database settings and secrets;
the entrypoint takes the command as its arguments:

```bash
podman run --rm -it --env-file trailog.env -v ./secrets:/run/secrets:ro \
  ghcr.io/martinzitka/trailog-server:X.Y.Z create-user --username alice --admin
```

`create-invite` prints a single-use code that lets someone register their own account.

## Backups

Back up the database; the server container holds nothing. Keep the secrets (database password,
JWT key, OIDC client secret) separately, in a password manager: the JWT key can be regenerated,
at the cost of signing everyone out.

A backup that leaves the machine **must be encrypted before it leaves** (CLAUDE.md): an
unencrypted dump in someone else's storage is your users' location history handed to a third
party. Restic and Borg both encrypt client-side.

### Dump

`pg_dump` in custom format, as the database owner, while the server runs (the dump is a
consistent snapshot). `--exclude-extension=postgis` (pg_dump 17 or newer) leaves out the
extension, which the restore target already has and the owner could not recreate:

```bash
# External PostgreSQL:
pg_dump -h db.example.org -U trailog -Fc --exclude-extension=postgis trailog > trailog.dump

# Compose stack:
docker compose -f infra/docker-compose.yml exec -T db \
  pg_dump -U trailog -Fc --exclude-extension=postgis trailog > trailog.dump
```

Create the file somewhere only you can read (`umask 077`), on the encrypted disk.

### Encrypt and ship

```bash
restic -r <repository> backup trailog.dump        # encrypted with the repository key
# or
borg create <repository>::trailog-{now} trailog.dump   # with a repokey or keyfile repository
```

Keep the repository key or passphrase somewhere other than the machine being backed up. Run the
dump and the upload on a schedule (cron or a systemd timer), and alert when it fails.

### Restore, and test it

A backup that has never been restored is a guess. Restore into a scratch database regularly, and
before every upgrade:

```sql
-- as a superuser
CREATE DATABASE trailog_restore OWNER trailog;
\connect trailog_restore
CREATE EXTENSION postgis;
```

```bash
pg_restore -h db.example.org -U trailog -d trailog_restore --no-owner --exit-on-error trailog.dump
```

Then point a server at it (`TRAILOG_DB_URL=.../trailog_restore`), sign in and look at your
activities. A real restore is the same against an empty `trailog` database, with the server
stopped.

A dump made without `--exclude-extension` contains `CREATE EXTENSION postgis`, its comment and
PostGIS's `spatial_ref_sys` rows, which a non-superuser cannot restore. Filter them out:

```bash
pg_restore -l trailog.dump | grep -v -e ' EXTENSION ' -e ' spatial_ref_sys ' > restore.list
pg_restore -h db.example.org -U trailog -d trailog_restore --no-owner --exit-on-error -L restore.list trailog.dump
```

## Upgrading

1. Read the release notes between your version and the target.
2. Take a backup, and know that it restores.
3. Change the pinned tag and restart. The server applies new migrations before it serves;
   watch the log for `Migrating schema`.

Migrations are forward-only. To go back, restore the backup taken before the upgrade and run the
old version against it.

## See also

- [`infra/README.md`](../infra/README.md): the Compose quick start, Authentik, private CAs.
- [ADR 0027](adr/0027-backend-stack.md) backend stack, [ADR 0029](adr/0029-local-authentication.md)
  local authentication, [ADR 0030](adr/0030-sign-in-through-an-identity-provider.md) identity
  providers, [ADR 0032](adr/0032-sync-protocol.md) sync protocol,
  [ADR 0037](adr/0037-client-address-behind-a-reverse-proxy.md) client address and the
  operator-created extension.
