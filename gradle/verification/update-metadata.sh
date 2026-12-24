#!/usr/bin/env bash
# Regenerates gradle/verification-metadata.xml from scratch (ADR 0035). Run it after changing
# any dependency or plugin version, from the repository root, with Docker running:
#
#   bash gradle/verification/update-metadata.sh
#
# 1. Empties the <components> list, keeping the <configuration> block (the trust rules), so
#    entries for versions no longer used do not accumulate.
# 2. Runs the build on this machine with --write-verification-metadata. That is the full
#    task set CI runs, :server:test included, so a passing run also proves the build works.
# 3. Adds the Linux entries CI needs, in a container (linux-metadata.sh).
#
# Review the result with `git diff gradle/verification-metadata.xml` before committing.
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

metadata=gradle/verification-metadata.xml
tasks="check :app:assembleDebug :app:assembleRelease :server:installDist"

grep -q "<components>" "$metadata"
sed -i '/<components>/,/<\/components>/{/<components>/!{/<\/components>/!d}}' "$metadata"

# shellcheck disable=SC2086
./gradlew --write-verification-metadata sha256 $tasks

bash gradle/verification/linux-metadata.sh
