# 28. Server schema: tenancy, geometry and privacy zones from V1

Date: 2026-12-24

## Status

Accepted. The tombstone decision below is superseded by ADR 0032: deletes now purge the raw data
and leave only a row in `activity_tombstones`.

## Context

M3.1 requires a multi-tenant schema, stored geometry and privacy zones from the first
migration, because retrofitting any of them onto a populated database is the expensive path.

## Decision

- **Every per-user table's primary key starts with `user_id`.** That includes activities:
  `(user_id, id)`. Client-generated UUIDv7 ids are unique per tenant, not globally. Otherwise one
  user uploading an id another user holds would hit a key conflict and learn that the other row
  exists. Child tables (`raw_points`, `sensor_samples`, `activity_stats`) reference
  `(user_id, activity_id)`, so a child row cannot point into another tenant.
- **Raw points are stored one row per fix, exactly as received,** keyed by their `ordinal` in the
  uploaded stream. There is no unique constraint on time, because duplicates are kept and readers
  dedupe (CLAUDE.md). The ordinal makes a retried upload idempotent.
- **The route is `geography(MultiLineString, 4326)`, not `LineString`.** The plan says
  LineString, but one line per recording segment is what keeps a gap from being drawn or measured
  as a straight line. Alongside it are a `bbox` polygon and a simplified `preview`
  MultiLineString, all with GiST indexes. They are derived and recomputable from `raw_points`.
  PostGIS promotes a LineString to a MultiLineString on insert, so the column type cannot stop a
  bad writer. Only the writer can join no two segments.
- **Statistics are a cache with an algorithm version,** like the phone's (ADR 0026). They are
  computed by `:core`.
- **Privacy zones** are a centre `geography(Point)` plus a radius in metres, per user.
- **Identities:** `users.password_hash` is nullable, and `user_identities (issuer, subject)` links
  OIDC accounts, so sign-in through an identity provider needs no change to the users table.
  Auth's own tables (sessions, refresh tokens, invites, throttling) arrive with M3.2 as later
  migrations.
- **Deletes are tombstones** (`activities.deleted_at`). Mutable metadata is name, notes, type
  and visibility. `visibility` admits only `private` until sharing exists.

## Consequences

- Every query needs `user_id` to use an index, which makes forgetting the tenant scope slow as
  well as wrong.
- Moving an activity between tenants is a copy with a new id. That is how M5.3 sharing is meant
  to work anyway.
