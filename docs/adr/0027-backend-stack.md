# 27. Backend stack: Ktor 3.2, plain JDBC, Flyway, Testcontainers

Date: 2026-12-24

## Status

Accepted

## Context

M3.1 starts `:server`. CLAUDE.md fixes Ktor, PostgreSQL with PostGIS and Flyway. It leaves open
the Ktor version, how the server talks to the database, and how the server is tested.

## Decision

- **Ktor 3.2.x.** It is the newest Ktor line built with Kotlin 2.1, the project's compiler
  (ADR 0003). Ktor 3.3 needs Kotlin 2.2 and 3.4+ needs 2.3. Moving to a newer Ktor means bumping
  Kotlin for the whole build, including Compose and KSP. That is its own change and does not ride
  along with a backend milestone.
- **Plain JDBC with HikariCP. No ORM and no query DSL.** Spatial work is PostGIS SQL
  (`ST_MakeLine`, `ST_Simplify`, `ST_DWithin`), and an ORM would stand between that SQL and us. Every
  statement is a `PreparedStatement` with bound parameters. A string-built query is a review
  failure.
- **Flyway, forward-only,** from `server/src/main/resources/db/migration`. `clean` is disabled in
  code.
- **Configuration from the environment only,** with a `_FILE` variant of every variable for
  Docker secrets. There are no defaults for secrets, and a missing one stops startup.
- **Tests run against real PostGIS** (`postgis/postgis` in Testcontainers). There is one container
  per test run, and tests isolate themselves by creating their own users. `./gradlew check` now
  needs a Docker daemon. GitHub's ubuntu runners have one.
- **Logging is poor by design.** A request line is the method, the path and the status: no query
  string, header or body. An unhandled exception is logged as class names and stack frames,
  without messages, because PostgreSQL error messages quote the failing row.

## Consequences

- Newer Ktor waits for a project-wide Kotlin bump. Renovate's Ktor PRs above 3.2 fail until then.
- More SQL by hand than an ORM would need, but each query is visible and the tenant scoping in it
  can be reviewed.
- Developers need Docker to run `check`.
