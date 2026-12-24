# 35. Gradle dependency verification: sha256 checksums for every OS the build runs on

Date: 2026-12-24

## Status

Accepted

## Context

CLAUDE.md (Security standards, Supply chain) requires Gradle dependency verification metadata to
be committed. Without it, the build runs whatever bytes the repositories (Google Maven, Maven
Central, the Gradle Plugin Portal) serve for a coordinate. A compromised or substituted artifact,
whether a library, a Gradle plugin or the Kotlin compiler, would run on the developer's machine
and in CI, and libraries would ship inside the APK and the server image.

Gradle verifies every resolved artifact (jar, aar, pom, Gradle module metadata) against
`gradle/verification-metadata.xml` when that file exists, and fails the build on a missing or
mismatching entry. Two things make that file awkward here:

- Gradle writes entries only for what the build resolves on the machine generating them. A few
  artifacts differ by OS: AGP downloads `aapt2` as `aapt2-<version>-windows.jar`,
  `-linux.jar` or `-osx.jar`. The developer builds on Windows; CI builds on Linux.
- Some artifacts are resolved only by particular tasks: Android lint's own classpath, aapt2,
  the Kotlin compiler and build tools, the Robolectric `android-all-instrumented` jars (pinned
  in the version catalog). A metadata file generated from `./gradlew dependencies` alone misses
  them.

## Decision

### What is verified

`gradle/verification-metadata.xml` holds a sha256 checksum for every artifact resolved by the
task set below, on both Windows and Linux:

```
check :app:assembleDebug :app:assembleRelease :server:installDist
```

`check` is what CI runs; it compiles, tests and lints every module. The two assemble tasks
cover release-only resolution and packaging. `:server:installDist` is what `server/Dockerfile`
runs, and that image build now verifies too, because it copies `gradle/`.

`<verify-metadata>` is on, so poms and `.module` files are checked as well as jars. The one
trust rule is for `-sources.jar` and `-javadoc.jar`, which an IDE downloads for navigation and
the build never runs. Without it, every "download sources" in Android Studio fails verification.

### Checksums, not signatures

Signature verification (`<verify-signatures>true`) is **not** enabled. It was considered with a
committed keyring, which is the only form compatible with an offline, reproducible build:
`--write-verification-metadata pgp,sha256 --export-keys` fetches keys once at generation time,
writes `gradle/verification-keyring.keys`, and the build then verifies with keyservers disabled.
Most artifacts here are signed (Maven Central requires it, and AGP and AndroidX on Google Maven
publish `.asc` files), so coverage would be good. It is still not worth it now:

- **It adds little unless a person vets the keys.** Generation trusts whatever key signed the
  artifact it downloaded, exactly as checksum generation trusts whatever bytes it downloaded.
  The real gain of signatures is that a later version signed by an already-trusted key verifies
  without a new trust decision, and that a version compromised before we first pinned it is
  caught if the attacker lacks the publisher's key. Both only hold if each key was checked
  against the publisher's own documentation when first trusted. Hundreds of transitive
  artifacts from dozens of signers make that a standing chore for one developer.
- **Keyservers at generation time.** Exporting a keyring still needs the keyservers to answer
  for every new signer, and they are slow and often unavailable. A dependency bump should not
  depend on them.
- **Checksums already pin the bytes.** With checksums, a substituted or tampered artifact of a
  version we have already pinned fails the build, which is the attack that matters for an
  existing dependency set.

This is revisited if the project gains contributors (more people bumping dependencies makes
"same key as last time" more valuable) or if a signed-artifact incident makes it pressing.

### Windows and Linux entries

The file is generated in two passes into one file:

1. On the developer's machine (Windows), with the full task set, including `:server:test`
   against Docker.
2. In a Linux container, by `gradle/verification/linux-metadata.sh`. It streams the working
   tree into `eclipse-temurin:17-jdk-noble` (the image the server build uses), installs the
   Android SDK packages CI installs (command-line tools pinned by URL and sha256), runs the same
   tasks except `:server:test` with `--write-verification-metadata sha256`, and copies back only
   the merged metadata file. `:server:test` is skipped because it needs a Docker daemon, and
   nothing it resolves differs by OS.

Gradle merges new entries into an existing file, so the second pass adds only what the first
did not see. Today that is the Linux aapt2 jar, plus a handful of BOM poms and `.module` files
(`junit-bom`, `jackson-base`) that Gradle fetches when resolving from an empty cache but not
from the developer's warm one. The script starts the container's dependency cache empty on
every run (only the Gradle distribution and the Android SDK are kept in Docker volumes), so the
second pass also catches that class of difference, whatever state a CI runner's cache is in.
A Mac developer would add a third pass the same way; none exists now.

`gradle/verification/update-metadata.sh` runs both passes; the README ("Dependency
verification") says when to run it.

### Keeping the file clean

Gradle only ever adds entries, so a version bump leaves the old version's entries behind. The
update script therefore empties the `<components>` list (keeping the `<configuration>` block
with the trust rules) and regenerates it from scratch, both passes, rather than incrementally. Gradle sorts the output, so regenerating an unchanged build produces an
identical file, and a dependency bump shows up as a readable diff.

### Dependency update bot

Renovate is configured (`renovate.json`), not Dependabot. (Configured is not the same as
running: the hosted Renovate app has to be installed on the repository, which is a GitHub
setting, not a file here.) Dependabot cannot update
`verification-metadata.xml` at all, so every Dependabot PR would fail CI.

Renovate updates the file when it exists with verification on, by running
`./gradlew --write-verification-metadata sha256 dependencies`. It only does so where the
Gradle wrapper is allowed to execute (`allowedUnsafeExecutions: ["gradleWrapper"]`), which is
an administrator setting of the Renovate instance, not of this repository. And `dependencies`
does not run the tasks that resolve lint, aapt2 or the Kotlin build tools, so even where
Renovate does regenerate, a bump of AGP or Kotlin will still be missing entries.

So a Renovate PR that fails CI with a dependency verification error is fixed by hand: check out
its branch, run the update procedure, push. Gradle's report
(`build/reports/dependency-verification/`) is in the CI run's uploaded `reports` artifact and
names the missing or mismatching artifacts. A failing PR is the intended behaviour: it is the
point where a person looks at a new artifact before it runs.

No bot or workflow that commits to branches was added. That would need a token with write
access, and would turn verification into a rubber stamp.

## Consequences

- A dependency or plugin bump is now a two-step change: edit the catalog, regenerate the
  metadata. A bump without the second step fails locally and in CI, naming the artifact.
- A tampered artifact, or one substituted by a repository or a proxy, fails the build instead
  of running.
- Regenerating needs Docker locally. It already needs Docker for `:server`'s tests.
- An AGP bump changes the aapt2 jars, so it always needs both passes. A pure-JVM library bump
  usually needs only the first, but the procedure runs both anyway, so it stays one procedure.
