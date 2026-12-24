-- M3.3 sync (ADR 0032). Forward-only.

-- One sequence for every change the sync feed reports. A row takes a fresh value when it is
-- created, when its metadata changes and when it becomes a tombstone; the feed is "everything of
-- mine with seq > cursor". Global rather than per user, so it needs no bookkeeping table; values
-- are never compared across users. Writers take a per-user advisory lock before calling nextval,
-- so within one user seq order is commit order and a reader can never skip a row that commits late.
CREATE SEQUENCE sync_seq AS bigint;

-- A deleted activity is purged; only this row remains, so the delete reaches every other device
-- and a device that missed it cannot upload the activity again. No coordinate, no metadata.
CREATE TABLE activity_tombstones (
    user_id    uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    id         uuid        NOT NULL,
    deleted_at timestamptz NOT NULL,
    seq        bigint      NOT NULL DEFAULT nextval('sync_seq'),
    PRIMARY KEY (user_id, id)
);

CREATE INDEX activity_tombstones_user_seq ON activity_tombstones (user_id, seq);

-- ADR 0028 kept a deleted activity's raw data behind activities.deleted_at. Deletes now purge
-- (ADR 0032, consistent with the phone's ADR 0012): move each existing tombstone over, and delete
-- the activity, which cascades to raw_points, sensor_samples and activity_stats.
INSERT INTO activity_tombstones (user_id, id, deleted_at)
SELECT user_id, id, deleted_at FROM activities WHERE deleted_at IS NOT NULL ORDER BY deleted_at;

DELETE FROM activities WHERE deleted_at IS NOT NULL;

ALTER TABLE activities DROP COLUMN deleted_at;

-- The ContentHash (core, ADR 0032) of the activity's raw points and sensor samples: what makes a
-- re-upload idempotent and a changed one a conflict. Nullable only for rows stored before this
-- migration, which no deployment holds: SQL cannot compute the hash, so the repository fills a
-- missing one from the stored points the first time it needs it. Every new row is written with one.
ALTER TABLE activities
    ADD COLUMN content_hash text CHECK (content_hash ~ '^v[0-9]+:[0-9a-f]{64}$');

ALTER TABLE activities ADD COLUMN seq bigint;
UPDATE activities SET seq = nextval('sync_seq');
ALTER TABLE activities
    ALTER COLUMN seq SET NOT NULL,
    ALTER COLUMN seq SET DEFAULT nextval('sync_seq');

CREATE INDEX activities_user_seq ON activities (user_id, seq);
