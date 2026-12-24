-- M3.1 foundation (ADR 0028). Forward-only: never edit this file once merged; add V2, V3, ...
--
-- Tenancy: every row that belongs to a user carries user_id, and every per-user table's primary
-- key starts with it. A client-generated activity id is therefore unique per user, not globally:
-- one user uploading an id another user already holds conflicts with nothing and reveals nothing.
--
-- Units: SI everywhere (CLAUDE.md). Metres, seconds, metres per second, degrees, Pascals. Column
-- names carry no unit suffix. Durations are stored as double precision seconds.

CREATE EXTENSION IF NOT EXISTS postgis;

-- ---------------------------------------------------------------------------------------------
-- Users and identities
-- ---------------------------------------------------------------------------------------------

CREATE TABLE users (
    id            uuid        PRIMARY KEY,
    -- Login name for local-password sign-in, and the display fallback. Compared case-insensitively.
    username      text        NOT NULL CHECK (length(username) BETWEEN 1 AND 64),
    display_name  text        CHECK (length(display_name) <= 128),
    role          text        NOT NULL DEFAULT 'user' CHECK (role IN ('user', 'admin')),
    -- Argon2id PHC string. NULL for an account that signs in only through an identity provider.
    password_hash text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    -- A disabled account can sign in to nothing; its data stays until it is deleted.
    disabled_at   timestamptz
);

CREATE UNIQUE INDEX users_username_unique ON users (lower(username));

-- An external identity (OIDC: issuer + subject) linked to a user. A user may hold several, or none.
CREATE TABLE user_identities (
    user_id       uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    issuer        text        NOT NULL,
    subject       text        NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    last_login_at timestamptz,
    PRIMARY KEY (issuer, subject)
);

CREATE INDEX user_identities_user ON user_identities (user_id);

-- ---------------------------------------------------------------------------------------------
-- Activities
-- ---------------------------------------------------------------------------------------------

CREATE TABLE activities (
    user_id     uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    -- Client-generated UUIDv7. The server never mints an activity id.
    id          uuid        NOT NULL,
    -- core ActivityType name. Text rather than an enum so a new type is not a migration.
    type        text        NOT NULL CHECK (length(type) BETWEEN 1 AND 64),
    -- The only mutable fields: name, notes, type, visibility (last-write-wins on updated_at).
    name        text        NOT NULL DEFAULT '' CHECK (length(name) <= 256),
    notes       text        NOT NULL DEFAULT '' CHECK (length(notes) <= 10000),
    visibility  text        NOT NULL DEFAULT 'private' CHECK (visibility IN ('private')),
    -- First and last raw fix; NULL only for an activity with no points.
    start_time  timestamptz,
    end_time    timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    -- Tombstone: a delete propagates to other devices by sync instead of vanishing.
    deleted_at  timestamptz,

    -- Derived geometry, recomputable from raw_points. One line per recording segment: a
    -- MultiLineString, never a LineString, so no geometry ever joins the end of one segment to
    -- the start of the next.
    route       geography(MultiLineString, 4326),
    -- Envelope of the route, for "activities in this map view".
    bbox        geometry(Polygon, 4326),
    -- Simplified route for list and map previews.
    preview     geometry(MultiLineString, 4326),

    PRIMARY KEY (user_id, id)
);

CREATE INDEX activities_user_start ON activities (user_id, start_time DESC);
CREATE INDEX activities_route ON activities USING gist (route);
CREATE INDEX activities_bbox ON activities USING gist (bbox);
CREATE INDEX activities_preview ON activities USING gist (preview);

-- Every fix exactly as the phone recorded it. Immutable and sacred: no filtering, no dedupe, no
-- unique constraint on time (duplicates are kept; readers sort and dedupe). `ordinal` is the fix's
-- position in the uploaded stream, which makes a retried upload idempotent.
CREATE TABLE raw_points (
    user_id       uuid             NOT NULL,
    activity_id   uuid             NOT NULL,
    ordinal       integer          NOT NULL CHECK (ordinal >= 0),
    segment_index integer          NOT NULL CHECK (segment_index >= 0),
    time          timestamptz      NOT NULL,
    latitude      double precision NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude     double precision NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    -- Metres above the WGS84 ellipsoid, as reported. Not mean sea level.
    altitude      double precision,
    accuracy      double precision,
    speed         double precision,
    bearing       double precision,
    pressure      double precision,
    PRIMARY KEY (user_id, activity_id, ordinal),
    FOREIGN KEY (user_id, activity_id) REFERENCES activities (user_id, id) ON DELETE CASCADE
);

-- Sensor readings (heart rate and kin), a stream of their own (ADR 0023). `value` is in the
-- type's unit, which core SensorType fixes per type.
CREATE TABLE sensor_samples (
    user_id     uuid             NOT NULL,
    activity_id uuid             NOT NULL,
    ordinal     integer          NOT NULL CHECK (ordinal >= 0),
    type        text             NOT NULL CHECK (length(type) BETWEEN 1 AND 64),
    time        timestamptz      NOT NULL,
    value       double precision NOT NULL,
    PRIMARY KEY (user_id, activity_id, ordinal),
    FOREIGN KEY (user_id, activity_id) REFERENCES activities (user_id, id) ON DELETE CASCADE
);

-- Statistics computed by :core over raw_points. A cache: rows whose algorithm_version is behind
-- core Statistics.ALGORITHM_VERSION are stale and recomputed (the backfill job, M3.4).
CREATE TABLE activity_stats (
    user_id           uuid             NOT NULL,
    activity_id       uuid             NOT NULL,
    algorithm_version integer          NOT NULL,
    distance          double precision NOT NULL,
    elapsed_time      double precision NOT NULL,
    moving_time       double precision NOT NULL,
    average_speed     double precision NOT NULL,
    max_speed         double precision NOT NULL,
    elevation_gain    double precision NOT NULL,
    elevation_loss    double precision NOT NULL,
    segment_count     integer          NOT NULL,
    point_count       integer          NOT NULL,
    computed_at       timestamptz      NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, activity_id),
    FOREIGN KEY (user_id, activity_id) REFERENCES activities (user_id, id) ON DELETE CASCADE
);

-- ---------------------------------------------------------------------------------------------
-- Privacy zones
-- ---------------------------------------------------------------------------------------------

-- A named centre and radius. Track data inside a zone is suppressed on outbound shares and
-- exports where the user asks for it. The UI comes later; the schema should not have to change.
CREATE TABLE privacy_zones (
    user_id    uuid                   NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    id         uuid                   NOT NULL,
    name       text                   NOT NULL CHECK (length(name) BETWEEN 1 AND 128),
    center     geography(Point, 4326) NOT NULL,
    radius     double precision       NOT NULL CHECK (radius > 0 AND radius <= 100000),
    created_at timestamptz            NOT NULL DEFAULT now(),
    updated_at timestamptz            NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, id)
);

CREATE INDEX privacy_zones_center ON privacy_zones USING gist (center);
