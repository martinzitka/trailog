# 36. Publish the server image to the GitHub Container Registry

Date: 2026-12-25

## Status

Accepted

## Context

Until now the only way to run the server was to clone the repository and let
`infra/docker-compose.yml` build `server/Dockerfile`. That has three costs for an operator:

- **Some runtimes cannot build at all.** Incus OCI containers, for example, are created from an
  image in a registry; there is no local build step to hook into. The same holds for most
  appliance-style container managers on NAS boxes and home servers.
- **The server host has to build Java.** The build downloads a Gradle distribution and every
  server dependency and runs for minutes. A small home server is the wrong place for that, and
  it ties every update to a fresh clone and rebuild.
- **No two installations run the same bytes.** Each one compiled its own image from whatever
  commit it had. A bug report cannot name the build it came from.

A published image fixes all three: the operator downloads a compose file, pins a version and
pulls.

## Decision

### Where: ghcr.io

The image is published as `ghcr.io/<owner>/trailog-server` by
`.github/workflows/server-image.yml`.

- **GitHub already hosts the code**, the CI and the releases. GHCR adds no new account, no new
  party and no secret: the workflow pushes with its own `GITHUB_TOKEN`.
- **No user data passes through it.** The registry holds the server's code, nothing more. An
  operator pulling the image tells GitHub that they run Trailog and from which address, the
  same as cloning the repository does today. Their activities never go near it. This does not
  touch the "no third-party egress" rule, which is about the user's activity data, and the
  running server still contacts nothing but its own database (and an identity provider the
  operator configured).
- **The package is public**, so pulling needs no credentials and the image is available
  wherever the code is.

Docker Hub was not chosen: it would be a second account to maintain, with rate limits on
anonymous pulls, for no gain.

### Tags

| Event | Tags |
|---|---|
| git tag `vX.Y.Z` | `X.Y.Z`, `X.Y`, `latest` |
| push to `main` | `main`, `sha-<short commit>` |
| pull request | built for `linux/amd64` to check the Dockerfile, never pushed |

- `X.Y.Z` is the one to pin. It is never re-pushed, so a server running `1.2.3` today runs the
  same image next year. Updating is changing that tag and pulling, which is also how to roll
  back.
- `X.Y` follows patch releases of one minor version, for operators who want fixes without
  thinking about them.
- `latest` follows the newest release, never a pre-release (`v1.3.0-rc.1` gets only its own
  tag). It is offered because tools expect it; the install bundle does not use it.
- `main` is the newest development build, for testing a fix before it is released. It moves on
  every merge and is not for a server anyone relies on. `sha-<short>` names one such build
  exactly, so a bug report against `main` can say which.

Tags are computed by `docker/metadata-action` from the git ref, so the scheme lives in one
place.

### Multi-arch, with a native build stage

Images are built for `linux/amd64` and `linux/arm64`: Raspberry Pi-class boards and ARM VPSes
are common home-server hardware.

The Dockerfile's build stage is declared `FROM --platform=$BUILDPLATFORM`. `installDist`
produces JVM bytecode and start scripts, identical for every target platform, so Gradle runs
once, natively on the CI runner, and both runtime images copy the same output. Running Gradle
and the Kotlin compiler under QEMU for arm64 would take many times longer for an identical
result. Only the runtime stage is per-platform; its single `RUN` (creating the unprivileged
user) is the only step that runs emulated. A plain `docker build` sets `BUILDPLATFORM` to the
host's own platform, so building from source is unchanged.

Gradle dependency verification (ADR 0035) runs in that stage exactly as it does for a local
build: the image build fails on an artifact that does not match `verification-metadata.xml`.

### Supply chain of the workflow

- Every action is pinned to a full commit SHA, with the version in a comment, so a moved tag
  in an action's repository cannot change what runs with `packages: write`.
- Only the publishing job gets `packages: write`; the pull-request job has `contents: read`
  only and no registry login, so a pull request cannot push an image.
- Layer cache is GitHub Actions' own cache. Pull requests read it and never write it.

### Build provenance

The publishing job attests build provenance with `actions/attest-build-provenance`. It needs no
party beyond GitHub (and the public Sigstore instance GitHub uses for public repositories),
costs nothing, and lets an operator check that an image was built by this repository's
workflow from a given commit:

```bash
gh attestation verify oci://ghcr.io/<owner>/trailog-server:1.2.3 --owner <owner>
```

The attestation is pushed to the registry next to the image. It needs `id-token: write` and
`attestations: write`, on the publishing job only.

### Labels

The image carries the standard OCI labels (`source`, `revision`, `created`, `title`,
`description`, `version`), set by `docker/metadata-action`. `source` is what links the package
to the repository on GitHub. The descriptions are also set as index annotations, because a
multi-arch image is an index and that is where ghcr.io looks.

`org.opencontainers.image.licenses` is not set by hand: `metadata-action` fills it in from the
license GitHub detects for the repository, `AGPL-3.0` since the `LICENSE` file was added after
this ADR.

### Install bundle

`infra/install/` holds what an operator downloads instead of cloning: `docker-compose.yml`
(the published image, with the same hardening, secrets and loopback-only port as
`infra/docker-compose.yml`), `.env.example`, an optional `docker-compose.oidc.yml` overlay,
and `init-secrets.sh`, which creates the secret files and never overwrites one. The version is
required (`TRAILOG_VERSION`); there is no default, so nobody runs `latest` by accident.

OIDC stays an overlay rather than empty settings in the base file. Empty `TRAILOG_OIDC_*`
values do mean "unset" to the server, but the client secret is a Compose secret, and Compose
refuses to start when a secret's file does not exist.

`infra/docker-compose.yml` remains the build-from-source stack for development.

## Consequences

- Operators can run Trailog from a registry image, including on runtimes that cannot build, and
  update by changing one tag.
- A release is now: tag `vX.Y.Z` on `main`, push the tag. The workflow does the rest.
- **One manual step, once:** a package that a workflow creates under a personal account starts
  out private, and a workflow's `GITHUB_TOKEN` cannot change package visibility. After the
  first publish, the owner sets it public in the package's settings
  (Package settings → Danger Zone → Change visibility → Public). Until then, pulls fail with
  "unauthorized" for everyone else.
- The image must stay free of anything private. The `.dockerignore` allowlist already keeps
  everything but the server's sources out of the build context, and the image only contains the
  build output.
- Every merge to `main` publishes an image. That is cheap (public packages cost nothing on
  GHCR), and old `sha-` tags can be pruned later if they ever get in the way.
