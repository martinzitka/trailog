# Secrets

Files in this directory are mounted into the containers as Docker secrets. Everything here
except this README is gitignored. Never commit a secret, and never copy one into an
environment variable or `.env` file.

| File | Used by | Create with |
|---|---|---|
| `db_password` | `db` (sets the password on first start) and `server` | `openssl rand -base64 32 > infra/secrets/db_password` |
| `jwt_secret` | `server` (signs access tokens) | `openssl rand -base64 48 > infra/secrets/jwt_secret` |
| `oidc_client_secret` | `server`, only with `docker-compose.oidc.yml` | paste the client secret from Authentik |

See [`../README.md`](../README.md) for the full setup, including file permissions.
