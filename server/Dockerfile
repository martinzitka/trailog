# Trailog server image. Build from the repository root:
#
#   docker build -f server/Dockerfile -t trailog-server .
#
# infra/docker-compose.yml does this for you. See infra/README.md. Release images are built by
# .github/workflows/server-image.yml and published to ghcr.io (ADR 0036).

# --- Build -------------------------------------------------------------------------------
# Runs on the builder's own platform even in a multi-platform build (ADR 0036): installDist
# produces JVM bytecode and scripts, identical for every target, so building it once natively
# avoids running Gradle under emulation. Only the runtime stage below is per-platform. A plain
# `docker build` sets BUILDPLATFORM to the host's platform, so nothing changes there.
FROM --platform=$BUILDPLATFORM eclipse-temurin:17-jdk-noble AS build

WORKDIR /src

COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/ gradle/
COPY core/build.gradle.kts core/
COPY core/src/main core/src/main
COPY server/build.gradle.kts server/
COPY server/src/main server/src/main

# trailog.serverOnly makes settings.gradle.kts include only :core and :server: the build
# context carries no app/ or tools/, and this stage has no Android SDK. The cache mount keeps
# the Gradle distribution and dependencies between builds without baking them into a layer.
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon -Ptrailog.serverOnly=true :server:installDist

# --- Runtime -----------------------------------------------------------------------------
FROM eclipse-temurin:17-jre-noble

# A fixed, unprivileged UID that owns nothing in the image. The application files stay
# root-owned and read-only to it.
RUN groupadd --system --gid 10001 trailog \
 && useradd --system --uid 10001 --gid trailog --no-create-home --shell /usr/sbin/nologin trailog

COPY --from=build /src/server/build/install/server /opt/trailog

USER trailog:trailog
WORKDIR /opt/trailog

ENV TRAILOG_HOST=0.0.0.0 \
    TRAILOG_PORT=8080
EXPOSE 8080

# curl ships in the Temurin Ubuntu base image, so the check needs nothing installed. /health
# also round-trips the database, so "healthy" means the server can actually serve.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl --fail --silent --show-error --max-time 4 "http://127.0.0.1:${TRAILOG_PORT}/health" > /dev/null || exit 1

ENTRYPOINT ["/opt/trailog/bin/server"]
