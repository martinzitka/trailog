# Trailog

A privacy-first GPS activity tracker for cycling, MTB, running, hiking and walking.
Self-hosted, no third-party analytics, no telemetry, no paywalls. See
[`CLAUDE.md`](CLAUDE.md) for the principles and [`IMPLEMENTATION_PLAN.md`](IMPLEMENTATION_PLAN.md)
for the roadmap.

**Status: M1 — Android app.** The `:core` domain (M1.2), the durable recording engine and
on-device recovery (M1.3), and Room persistence with a recompute path (M1.4) are done and
device-proven. **M1.5 (screens) is in progress:** the Compose navigation scaffold and the
**Record** screen are built; History, Activity detail, Sensors and Settings follow. The M0
recording spike has been removed — the app is now real code with application id
`io.github.martinzitka.trailog` (debug: `…​.debug`).

## Modules

| Module | What | Depends on |
|---|---|---|
| `:core` | Pure Kotlin/JVM. Domain models, geodesy, IDs, statistics, GPX parsing. Zero Android/Ktor. | — |
| `:app`  | Android app: Compose UI, Room, the recording foreground service. | `:core` |
| `:server` | Ktor backend on PostgreSQL + PostGIS: sync, backup, analysis, web viewing. | `:core` |
| `:tools:importer` | JVM CLI that turns a Sports Tracker export into a Trailog archive. | `:core` |

See
[`docs/adr/`](docs/adr) for architecture decisions.

## Prerequisites

- JDK 17
- Android SDK: platform 35, build-tools 35 (for `:app`)
- A running Docker daemon (for `:server`'s tests, which use a real PostGIS via Testcontainers)
- A `local.properties` at the repo root with `sdk.dir=<your Android SDK path>` (gitignored)

## Build & test

```bash
./gradlew :core:test          # pure-Kotlin unit tests (the high-coverage bar)
./gradlew :app:testDebugUnitTest  # app JVM tests (ViewModels, Room, Compose via Robolectric)
./gradlew :app:assembleDebug  # build the debug APK
./gradlew check               # everything: build + tests + Android lint
```

The debug build carries `applicationIdSuffix = ".debug"` so it coexists with a future
release build on one device — the developer's real rides can live in the release build while
experimental debug builds are installed alongside.

### Dependency verification

Every artifact the build downloads is checked against a sha256 in
`gradle/verification-metadata.xml`, and a missing or mismatching one fails the build
([ADR 0035](docs/adr/0035-gradle-dependency-verification.md)). After changing a dependency or
plugin version in `gradle/libs.versions.toml` (or a build script), or when a Renovate PR fails CI
with "Dependency verification failed", regenerate the file, from the repo root, with Docker
running (Git Bash on Windows):

```bash
bash gradle/verification/update-metadata.sh
git diff gradle/verification-metadata.xml   # review: only the versions you changed should move
```

The script empties the checksum list (keeping the trust rules at the top), runs the full build
here with `--write-verification-metadata sha256`, then runs
`gradle/verification/linux-metadata.sh`, which repeats the build in a Linux container to add
the entries CI needs: aapt2 ships one jar per OS, and a cold dependency cache fetches a few
files a warm one skips. Expect it to take a while: two full builds.

Then commit the metadata with the version change. The diff is the list of new artifacts the build
will now run, which is worth a look; an entry for a group or artifact you did not expect is the
thing this exists to catch.

If Gradle prints "Dependency verification failed" without a version change, do not regenerate:
an artifact changed under a version already pinned. Find out why first.

## Run the server

The server and its PostgreSQL + PostGIS database run under Docker Compose. Create the database
password and the token signing key first; there are no defaults:

```bash
openssl rand -base64 32 > infra/secrets/db_password
openssl rand -base64 48 > infra/secrets/jwt_secret
docker compose -f infra/docker-compose.yml up -d --build
curl http://127.0.0.1:8080/health   # {"status":"ok"}
```

It listens on `127.0.0.1` only. See [`infra/README.md`](infra/README.md) for file permissions
and logs, and [`docs/deployment.md`](docs/deployment.md) for running it for real: TLS behind a
reverse proxy, an external PostgreSQL, accounts and backups. Building the server image needs no
Android SDK.

## Install on a device

`installDebug` builds and installs in one step. One-time phone setup: **Settings → About phone
→ tap "Build number" seven times** to unlock Developer options, then enable **USB debugging**;
plug in via USB and accept the "Allow USB debugging?" prompt.

```powershell
adb devices                   # confirm the phone is connected
./gradlew :app:installDebug   # build + install the debug APK
```

The app appears in the launcher as **"Trailog"**; its debug package id is
`io.github.martinzitka.trailog.debug`. To install a prebuilt APK manually:

```powershell
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

> Wireless option: after the first USB connect, `adb tcpip 5555` then
> `adb connect <phone-ip>:5555` runs the commands below without a cable.

## Recording (on device)

The **Record** tab drives the recording engine. From a cold start:

1. Grant **precise location + notifications** when prompted.
2. Set location to **"Allow all the time"** — this is what makes recording resume after a phone
   restart (a location foreground service cannot start from `BOOT_COMPLETED` on Android 14+
   without background location). The screen explains this and deep-links to system settings.
3. Exempt the app from **battery optimisation** when the warning appears — OEM power management
   will otherwise kill long recordings.
4. Pick an activity type and **Start**. Stop requires confirmation (an accidental stop loses a
   ride). An interrupted activity is surfaced on next open with the gap length and Resume/Finish.

Recording runs in a foreground service and continues with the screen off, the app backgrounded,
or the app swiped from recents. The screen is **not** kept on while recording (see
[ADR 0011](docs/adr/0011-record-screen-keep-on.md)).

> **Recording changes cannot be validated in an emulator or by automated tests** — they need a
> real outdoor run on the device. See `CLAUDE.md` ("Android specifics").

### Durability kill-matrix (developer)

Run these with the phone connected while a recording is in progress. `PKG` is the **debug**
package id. In PowerShell:

```powershell
$PKG = "io.github.martinzitka.trailog.debug"

adb shell am force-stop $PKG           # user-style kill; service restarts, new segment
adb shell am crash $PKG                # uncaught exception
$pid = adb shell pidof $PKG            # hard process kill
adb shell run-as $PKG kill -9 $pid
adb reboot                             # device restart with an activity in progress
```

After each, reopen the app and confirm the fix count kept climbing (no lost points before the
interruption) and a **new segment** began. Swiping from recents must **not** stop recording.
Draining the battery to shutdown and rebooting is a manual, one-time test — it cannot be scripted.

## Server administration

The server has no sign-up page and no default account. Accounts and invites are managed with
subcommands of the server binary: `bin/server` in the `installDist` output, and
`/opt/trailog/bin/server` in the Docker image.

```bash
docker compose -f infra/docker-compose.yml exec server /opt/trailog/bin/server create-user --username alice --admin
```

| Command | What it does |
|---|---|
| `create-user --username <name> [--admin] [--display-name <name>] [--no-password]` | Creates an account. `--no-password` makes one that signs in only through an identity provider. |
| `set-password --username <name>` | Sets a new password and signs the user out everywhere. The break-glass path. |
| `create-invite [--days <1-30>]` | Prints a single-use invite code (7 days by default). Only its hash is stored, so it is shown once. |
| `disable-user --username <name>` | Blocks sign-in and signs the user out everywhere. |
| `enable-user --username <name>` | Allows a disabled user to sign in again. |
| `link-identity --username <name> --issuer <url> --subject <sub>` | Lets an identity-provider (Authentik) account sign in as this existing user. See [infra/README.md](infra/README.md#sign-in-with-authentik). |
| `help` | Prints the usage text. |

Passwords are never given as arguments. In a terminal the command asks twice without echoing;
otherwise it reads the first line of stdin, so a password can come from a file or a pipe (use
`exec -T` so Compose does not allocate a terminal):

```bash
docker compose -f infra/docker-compose.yml exec -T server /opt/trailog/bin/server set-password --username alice < password.txt
```

The commands need only `TRAILOG_DB_URL`, `TRAILOG_DB_USER` and `TRAILOG_DB_PASSWORD` (or their
`_FILE` variants), apply any pending migrations first, and exit 0 on success, 1 on failure and
2 on a usage error. With no command, or `serve`, the binary starts the server.

## License

Copyright (C) 2026 Martin Zítka

Trailog is free software: you can redistribute it and/or modify it under the terms of the
[GNU Affero General Public License, version 3](LICENSE) as published by the Free Software
Foundation. It is distributed WITHOUT ANY WARRANTY; see the license for details.

The license covers the whole repository and every earlier commit in its history, including
those made before the `LICENSE` file was added, and the container images built from it.

The AGPL asks one thing beyond the GPL: if you run a **modified** Trailog server for other
people over a network, you must offer them the source code of your version. Running it
unmodified, or only for yourself, asks nothing of you.
