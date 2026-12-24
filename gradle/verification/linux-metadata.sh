#!/usr/bin/env bash
# Adds the Linux-only entries to gradle/verification-metadata.xml (ADR 0035).
#
# Gradle writes checksums only for what the build resolves on the machine it runs on, and a few
# artifacts differ by OS (AGP's aapt2 ships one jar per OS). Developers build on Windows and CI
# builds on Linux, so the metadata needs both. This script runs the same task set as the local
# step inside a Linux container, merging into the current file, and writes the result back.
#
# Normally run as the last step of update-metadata.sh. On its own, from the repository root:
#
#   bash gradle/verification/linux-metadata.sh
#
# Needs only Docker. The working tree is streamed into the container (tracked and untracked
# files, minus .gitignore'd ones such as build/ and local.properties), so nothing in the
# checkout is touched except gradle/verification-metadata.xml.
#
# The Gradle dependency cache starts empty on every run, on purpose: from an empty cache Gradle
# fetches (and so needs entries for) a few BOM poms and .module files that a warm cache skips,
# and a CI runner's cache can be cold. Only the Gradle distribution and the Android SDK are kept
# between runs, in named Docker volumes; remove them with
#   docker volume rm trailog-verification-gradle-dists trailog-verification-android-sdk
#
# :server:test is excluded: it needs a Docker daemon for Testcontainers, and nothing it
# resolves is OS-specific (CI runs it on Linux with the finished metadata anyway).
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

# Pinned with the image the server build uses (server/Dockerfile) and the SDK packages CI
# installs (.github/workflows/ci.yml).
IMAGE="eclipse-temurin:17-jdk-noble"
CMDLINE_TOOLS_URL="https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip"
CMDLINE_TOOLS_SHA256="7ec965280a073311c339e571cd5de778b9975026cfcbe79f2b1cdcb1e15317ee"
SDK_PACKAGES="platform-tools platforms;android-35 build-tools;35.0.0"
TASKS="check :app:assembleDebug :app:assembleRelease :server:installDist -x :server:test"

out="$(mktemp)"
trap 'rm -f "$out"' EXIT

git ls-files -z --cached --others --exclude-standard \
  | xargs -0 sh -c 'for f; do [ -e "$f" ] && printf "%s\0" "$f"; done' sh \
  | tar --null -cf - -T - \
  | MSYS_NO_PATHCONV=1 docker run --rm -i \
      -v trailog-verification-gradle-dists:/root/.gradle/wrapper/dists \
      -v trailog-verification-android-sdk:/opt/android-sdk \
      -e CMDLINE_TOOLS_URL="$CMDLINE_TOOLS_URL" \
      -e CMDLINE_TOOLS_SHA256="$CMDLINE_TOOLS_SHA256" \
      -e SDK_PACKAGES="$SDK_PACKAGES" \
      -e TASKS="$TASKS" \
      "$IMAGE" bash -c '
        set -euo pipefail
        exec 3>&1 1>&2   # everything to stderr; only the metadata goes to stdout
        # Unpack the tree first, before anything else can read stdin.
        mkdir -p /work && tar -xf - -C /work
        export ANDROID_HOME=/opt/android-sdk
        if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
          curl -sSfL -o /tmp/tools.zip "$CMDLINE_TOOLS_URL"
          echo "$CMDLINE_TOOLS_SHA256  /tmp/tools.zip" | sha256sum -c -
          mkdir -p /tmp/tools && cd /tmp/tools && jar xf /tmp/tools.zip
          mkdir -p "$ANDROID_HOME/cmdline-tools"
          rm -rf "$ANDROID_HOME/cmdline-tools/latest"
          mv /tmp/tools/cmdline-tools "$ANDROID_HOME/cmdline-tools/latest"
          chmod +x "$ANDROID_HOME"/cmdline-tools/latest/bin/*
        fi
        yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses > /dev/null || true
        # shellcheck disable=SC2086
        "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" $SDK_PACKAGES > /dev/null < /dev/null
        cd /work
        chmod +x gradlew
        # shellcheck disable=SC2086
        ./gradlew --no-daemon --no-configuration-cache --continue \
          --write-verification-metadata sha256 $TASKS
        cat gradle/verification-metadata.xml >&3
      ' > "$out"

# Refuse to write back anything that is not a whole metadata file.
grep -q "</verification-metadata>" "$out"
cp "$out" gradle/verification-metadata.xml
echo "Updated gradle/verification-metadata.xml; review with: git diff --stat"
