package io.github.martinzitka.trailog.server.activities

import io.github.martinzitka.trailog.core.filter.Filters
import io.github.martinzitka.trailog.core.model.Activity
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.model.SensorType
import io.github.martinzitka.trailog.core.stats.ActivityStats
import io.github.martinzitka.trailog.core.stats.Statistics
import io.github.martinzitka.trailog.core.sync.ActivityMetadata
import io.github.martinzitka.trailog.core.sync.ContentHash
import io.github.martinzitka.trailog.core.sync.SyncActivity
import io.github.martinzitka.trailog.core.sync.SyncLimits
import io.github.martinzitka.trailog.core.sync.Visibility
import io.github.martinzitka.trailog.server.db.codePointLength
import io.github.martinzitka.trailog.server.db.getInstant
import io.github.martinzitka.trailog.server.db.getNullableDouble
import io.github.martinzitka.trailog.server.db.getUuid
import io.github.martinzitka.trailog.server.db.setInstant
import io.github.martinzitka.trailog.server.db.setNullableDouble
import io.github.martinzitka.trailog.server.db.setUuid
import io.github.martinzitka.trailog.server.db.transaction
import kotlinx.datetime.Instant
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/**
 * One row of an activity list: metadata and cached statistics, no points.
 *
 * @property stats the cached statistics, or null if none were ever computed.
 * @property statsVersion the [Statistics.ALGORITHM_VERSION] that computed [stats]; a value behind
 *   the current one marks the cache stale (the backfill is M3.4).
 */
data class ActivitySummary(
    val id: UUID,
    val type: ActivityType,
    val name: String,
    val startTime: Instant?,
    val endTime: Instant?,
    val stats: ActivityStats?,
    val statsVersion: Int?,
)

/**
 * What the server holds for a live activity, short of its points.
 *
 * @property seq the sync sequence number of the last change to this activity (ADR 0032).
 */
data class ActivityState(
    val id: UUID,
    val seq: Long,
    val contentHash: String,
    val startTime: Instant?,
    val endTime: Instant?,
    val metadata: ActivityMetadata,
)

/** A live activity with all its raw data. */
data class StoredActivity(val state: ActivityState, val activity: Activity)

/** One entry of the changes feed: a live activity's [state], or a tombstone's [deletedAt]. */
data class ActivityChange(
    val id: UUID,
    val seq: Long,
    val state: ActivityState?,
    val deletedAt: Instant?,
)

/** The answer to a lookup by id. A tombstone is [Gone], not [Missing], so a client can tell. */
sealed interface Lookup<out T> {
    data class Found<T>(val value: T) : Lookup<T>
    data object Missing : Lookup<Nothing>
    data object Gone : Lookup<Nothing>
}

/** The outcome of [ActivityRepository.put]. */
sealed interface PutResult {
    /** Stored for the first time. */
    data class Created(val state: ActivityState) : PutResult

    /** Already stored with the same content hash; the metadata was merged last-write-wins. */
    data class Existing(val state: ActivityState) : PutResult

    /** Already stored with different raw data, which is never replaced. Nothing was changed. */
    data object Conflict : PutResult

    /** This user deleted the activity; it cannot come back. Nothing was changed. */
    data object Gone : PutResult
}

/**
 * Activities, their raw points and sensor samples, cached statistics, derived geometry (ADR 0028)
 * and their tombstones and sync sequence (ADR 0032).
 *
 * **Tenant-scoped by construction.** Every method takes the authenticated user's id first, and
 * every statement filters on it. There is no way to read or write a row without one. An id that
 * exists only under another user behaves exactly like an id that does not exist.
 *
 * **Raw points are write-once** (ADR 0032). They are stored exactly as given — in their uploaded
 * order, keyed by their position, with duplicates and out-of-order fixes kept — and never replaced.
 * The one normalisation is the storage's own: `timestamptz` keeps microseconds, so instants are
 * truncated to the microsecond ([ContentHash.truncateToMicros]) before they are written, and the
 * stored copy hashes exactly as the upload did. Only the derived geometry is computed from a
 * filtered view.
 *
 * **Deletes purge.** Points, samples, statistics and geometry all go; a tombstone of id and time is
 * all that remains, so the delete propagates and a stale device cannot resurrect the activity.
 *
 * **Writes are serialised per user** by a transaction-scoped advisory lock taken before anything
 * else, including before a sync sequence number is drawn. Within one user, sequence order is
 * therefore commit order, which is what lets a changes-feed reader never skip a row. It also makes
 * concurrent identical uploads harmless: the second waits, then finds the first.
 */
class ActivityRepository(private val dataSource: DataSource) {

    /**
     * Stores [sync] under [userId] if it is new, in one transaction: the activity row, all its raw
     * points and sensor samples, its statistics (computed by `:core`) and its geometry. An
     * interrupted call leaves nothing behind, so a retry is always safe.
     *
     * If the activity exists with the same [ContentHash], its metadata is merged exactly as
     * [patch] would and the result is [PutResult.Existing]. With a different hash it is a
     * [PutResult.Conflict] and nothing changes; if this user deleted it, [PutResult.Gone].
     *
     * Input is validated before anything reaches the database, so a bad value fails here with an
     * [IllegalArgumentException] that names the field and never the value. A database error
     * message would quote the failing row, coordinates included. (The HTTP layer validates with
     * `SyncValidation` first; this is the backstop.)
     */
    fun put(userId: UUID, sync: SyncActivity): PutResult {
        val normalised = normalise(sync)
        val activity = normalised.activity
        validate(activity, normalised.metadata)
        val hash = ContentHash.of(activity.points, activity.samples)
        return dataSource.transaction { c ->
            lockUser(c, userId)
            if (tombstoneTime(c, userId, activity.id) != null) return@transaction PutResult.Gone
            val existing = readState(c, userId, activity.id, forUpdate = true)
            if (existing == null) {
                insert(c, userId, normalised, hash)
                PutResult.Created(checkNotNull(readState(c, userId, activity.id)))
            } else if (existing.contentHash != hash) {
                PutResult.Conflict
            } else {
                PutResult.Existing(mergeMetadata(c, userId, existing, normalised.metadata))
            }
        }
    }

    /**
     * The activity [id] of [userId] rebuilt from its rows, points and samples in stored order, or
     * null if this user has none by that id (never uploaded, or deleted).
     */
    fun find(userId: UUID, id: UUID): Activity? = dataSource.connection.use { c ->
        readState(c, userId, id)?.let { loadActivity(c, userId, it) }
    }

    /** The activity [id] of [userId] with everything stored for it. */
    fun download(userId: UUID, id: UUID): Lookup<StoredActivity> = dataSource.connection.use { c ->
        val state = readState(c, userId, id)
        when {
            state != null -> Lookup.Found(StoredActivity(state, loadActivity(c, userId, state)))
            tombstoneTime(c, userId, id) != null -> Lookup.Gone
            else -> Lookup.Missing
        }
    }

    /**
     * Merges [metadata] into [userId]'s activity [id], last write wins: it is applied only if its
     * `updatedAt` is later than the stored one, and on a tie the stored value stays. Applying it
     * takes a new sync sequence number. A changed type recomputes the statistics and geometry,
     * which depend on it. Returns the state that won either way.
     */
    fun patch(userId: UUID, id: UUID, metadata: ActivityMetadata): Lookup<ActivityState> {
        val incoming = metadata.copy(updatedAt = ContentHash.truncateToMicros(metadata.updatedAt))
        validateMetadata(incoming)
        return dataSource.transaction { c ->
            lockUser(c, userId)
            val existing = readState(c, userId, id, forUpdate = true)
            when {
                existing != null -> Lookup.Found(mergeMetadata(c, userId, existing, incoming))
                tombstoneTime(c, userId, id) != null -> Lookup.Gone
                else -> Lookup.Missing
            }
        }
    }

    /**
     * Deletes [userId]'s activity [id] and everything stored for it, leaving a tombstone dated
     * [deletedAt], in one transaction. Idempotent: a second delete keeps the first tombstone, its
     * time and its sequence number. An id this user never uploaded gets a tombstone too, so a
     * device that still holds the activity cannot upload it later.
     */
    fun delete(userId: UUID, id: UUID, deletedAt: Instant) {
        dataSource.transaction { c ->
            lockUser(c, userId)
            c.prepareStatement("DELETE FROM activities WHERE user_id = ? AND id = ?").use { st ->
                st.setUuid(1, userId)
                st.setUuid(2, id)
                st.executeUpdate() // raw_points, sensor_samples and activity_stats cascade.
            }
            c.prepareStatement(
                """
                INSERT INTO activity_tombstones (user_id, id, deleted_at) VALUES (?, ?, ?)
                ON CONFLICT (user_id, id) DO NOTHING
                """.trimIndent(),
            ).use { st ->
                st.setUuid(1, userId)
                st.setUuid(2, id)
                st.setInstant(3, ContentHash.truncateToMicros(deletedAt))
                st.executeUpdate()
            }
        }
    }

    /** When [userId] deleted [id], or null if they have no tombstone for it. */
    fun tombstone(userId: UUID, id: UUID): Instant? = dataSource.connection.use { c -> tombstoneTime(c, userId, id) }

    /**
     * [userId]'s live activities and tombstones whose sequence number is greater than [after], in
     * sequence order, at most [limit] of them.
     */
    fun changes(userId: UUID, after: Long, limit: Int): List<ActivityChange> {
        require(limit > 0) { "limit must be positive" }
        return dataSource.connection.use { c ->
            val rows = c.prepareStatement(
                """
                SELECT id, seq, deleted_at, content_hash, start_time, end_time, name, notes, type,
                       visibility, updated_at
                FROM (
                    SELECT id, seq, NULL::timestamptz AS deleted_at, content_hash, start_time, end_time,
                           name, notes, type, visibility, updated_at
                    FROM activities WHERE user_id = ? AND seq > ?
                    UNION ALL
                    SELECT id, seq, deleted_at, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL
                    FROM activity_tombstones WHERE user_id = ? AND seq > ?
                ) changes
                ORDER BY seq
                LIMIT ?
                """.trimIndent(),
            ).use { st ->
                st.setUuid(1, userId)
                st.setLong(2, after)
                st.setUuid(3, userId)
                st.setLong(4, after)
                st.setInt(5, limit)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val deletedAt = rs.getInstant("deleted_at")
                            add(
                                ActivityChange(
                                    id = rs.getUuid("id"),
                                    seq = rs.getLong("seq"),
                                    state = if (deletedAt == null) rs.toPartialState() else null,
                                    deletedAt = deletedAt,
                                ),
                            )
                        }
                    }
                }
            }
            rows.map { change ->
                val partial = change.state ?: return@map change
                if (partial.contentHash.isNotEmpty()) return@map change
                change.copy(state = partial.copy(contentHash = ensureHash(c, userId, partial.id)))
            }
        }
    }

    /** All of [userId]'s live activities, newest start first. */
    fun summaries(userId: UUID): List<ActivitySummary> = dataSource.connection.use { c ->
        c.prepareStatement(
            """
            SELECT a.id, a.type, a.name, a.start_time, a.end_time,
                   s.algorithm_version, s.distance, s.elapsed_time, s.moving_time, s.average_speed,
                   s.max_speed, s.elevation_gain, s.elevation_loss, s.segment_count, s.point_count
            FROM activities a
            LEFT JOIN activity_stats s ON s.user_id = a.user_id AND s.activity_id = a.id
            WHERE a.user_id = ?
            ORDER BY a.start_time DESC NULLS LAST, a.id
            """.trimIndent(),
        ).use { st ->
            st.setUuid(1, userId)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val version = rs.getInt("algorithm_version").takeUnless { rs.wasNull() }
                        add(
                            ActivitySummary(
                                id = rs.getUuid("id"),
                                type = ActivityType.valueOf(rs.getString("type")),
                                name = rs.getString("name"),
                                startTime = rs.getInstant("start_time"),
                                endTime = rs.getInstant("end_time"),
                                stats = version?.let {
                                    ActivityStats(
                                        distance = rs.getDouble("distance"),
                                        elapsedTime = rs.getDouble("elapsed_time").seconds,
                                        movingTime = rs.getDouble("moving_time").seconds,
                                        averageSpeed = rs.getDouble("average_speed"),
                                        maxSpeed = rs.getDouble("max_speed"),
                                        elevationGain = rs.getDouble("elevation_gain"),
                                        elevationLoss = rs.getDouble("elevation_loss"),
                                        segmentCount = rs.getInt("segment_count"),
                                        pointCount = rs.getInt("point_count"),
                                    )
                                },
                                statsVersion = version,
                            ),
                        )
                    }
                }
            }
        }
    }

    // --- Writing ------------------------------------------------------------------------------

    /**
     * The per-user write lock, held until the transaction ends. Keyed by a namespace and the
     * user id's hash: a collision only makes two users wait for each other, never mixes data.
     */
    private fun lockUser(c: Connection, userId: UUID) {
        c.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)").use { st ->
            st.setInt(1, LOCK_NAMESPACE)
            st.setInt(2, userId.hashCode())
            st.executeQuery().close()
        }
    }

    private fun insert(c: Connection, userId: UUID, sync: SyncActivity, hash: String) {
        val activity = sync.activity
        val times = activity.points.map { it.time }
        val m = sync.metadata
        c.prepareStatement(
            """
            INSERT INTO activities (user_id, id, type, name, notes, visibility, start_time, end_time,
                                    updated_at, content_hash)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, activity.id)
            st.setString(3, m.type.name)
            st.setString(4, m.name)
            st.setString(5, m.notes)
            st.setString(6, m.visibility.wireName)
            st.setInstant(7, times.minOrNull())
            st.setInstant(8, times.maxOrNull())
            st.setInstant(9, m.updatedAt)
            st.setString(10, hash)
            st.executeUpdate()
        }
        insertPoints(c, userId, activity)
        insertSamples(c, userId, activity)
        upsertStats(c, userId, activity.id, Statistics.compute(activity))
        updateGeometry(c, userId, activity)
    }

    /** Applies [incoming] over [existing] if it is strictly newer; returns the winning state. */
    private fun mergeMetadata(c: Connection, userId: UUID, existing: ActivityState, incoming: ActivityMetadata): ActivityState {
        if (incoming.updatedAt <= existing.metadata.updatedAt) return existing
        c.prepareStatement(
            """
            UPDATE activities SET name = ?, notes = ?, type = ?, visibility = ?, updated_at = ?,
                                  seq = nextval('sync_seq')
            WHERE user_id = ? AND id = ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, incoming.name)
            st.setString(2, incoming.notes)
            st.setString(3, incoming.type.name)
            st.setString(4, incoming.visibility.wireName)
            st.setInstant(5, incoming.updatedAt)
            st.setUuid(6, userId)
            st.setUuid(7, existing.id)
            st.executeUpdate()
        }
        val updated = checkNotNull(readState(c, userId, existing.id))
        if (incoming.type != existing.metadata.type) {
            // Moving-time thresholds and the plausibility filter depend on the type.
            val activity = loadActivity(c, userId, updated)
            upsertStats(c, userId, activity.id, Statistics.compute(activity))
            updateGeometry(c, userId, activity)
        }
        return updated
    }

    /**
     * The stored content hash of [id], computing and saving it first if the row predates V5 and
     * has none. Saving it is not a change the feed reports: the data did not change.
     */
    private fun ensureHash(c: Connection, userId: UUID, id: UUID): String {
        val activity = loadActivity(c, userId, id, ActivityType.OTHER, "")
        val hash = ContentHash.of(activity.points, activity.samples)
        c.prepareStatement(
            "UPDATE activities SET content_hash = ? WHERE user_id = ? AND id = ? AND content_hash IS NULL",
        ).use { st ->
            st.setString(1, hash)
            st.setUuid(2, userId)
            st.setUuid(3, id)
            st.executeUpdate()
        }
        return hash
    }

    private fun normalise(sync: SyncActivity): SyncActivity {
        val a = sync.activity
        return SyncActivity(
            activity = a.copy(
                points = a.points.map { it.copy(time = ContentHash.truncateToMicros(it.time)) },
                samples = a.samples.map { it.copy(time = ContentHash.truncateToMicros(it.time)) },
            ),
            metadata = sync.metadata.copy(updatedAt = ContentHash.truncateToMicros(sync.metadata.updatedAt)),
        )
    }

    private fun validate(activity: Activity, metadata: ActivityMetadata) {
        // Messages name the field, never the value: an exception message can end up in a log.
        require(activity.type == metadata.type && activity.name == metadata.name) { "metadata disagrees with activity" }
        validateMetadata(metadata)
        activity.points.forEach { p ->
            require(p.latitude in -90.0..90.0) { "latitude out of range" }
            require(p.longitude in -180.0..180.0) { "longitude out of range" }
            require(p.segmentIndex >= 0) { "segmentIndex must not be negative" }
            require(p.time in SyncLimits.MIN_TIME..SyncLimits.MAX_TIME) { "time out of range" }
            listOf(p.altitude, p.accuracy, p.speed, p.bearing, p.pressure, p.verticalAccuracy, p.speedAccuracy, p.bearingAccuracy)
                .forEach { require(it == null || it.isFinite()) { "point value must be finite" } }
        }
        activity.samples.forEach { s ->
            require(s.value.isFinite()) { "sample value must be finite" }
            require(s.time in SyncLimits.MIN_TIME..SyncLimits.MAX_TIME) { "time out of range" }
        }
    }

    private fun validateMetadata(m: ActivityMetadata) {
        require(m.name.codePointLength() <= MAX_NAME_LENGTH) { "name is too long" }
        require(m.notes.codePointLength() <= SyncLimits.MAX_NOTES_LENGTH) { "notes are too long" }
        require(m.updatedAt in SyncLimits.MIN_TIME..SyncLimits.MAX_TIME) { "updatedAt out of range" }
    }

    private fun insertPoints(c: Connection, userId: UUID, activity: Activity) {
        if (activity.points.isEmpty()) return
        c.prepareStatement(
            """
            INSERT INTO raw_points (user_id, activity_id, ordinal, segment_index, time, latitude,
                                    longitude, altitude, accuracy, speed, bearing, pressure,
                                    vertical_accuracy, speed_accuracy, bearing_accuracy)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { st ->
            activity.points.forEachIndexed { ordinal, p ->
                st.setUuid(1, userId)
                st.setUuid(2, activity.id)
                st.setInt(3, ordinal)
                st.setInt(4, p.segmentIndex)
                st.setInstant(5, p.time)
                st.setDouble(6, p.latitude)
                st.setDouble(7, p.longitude)
                st.setNullableDouble(8, p.altitude)
                st.setNullableDouble(9, p.accuracy)
                st.setNullableDouble(10, p.speed)
                st.setNullableDouble(11, p.bearing)
                st.setNullableDouble(12, p.pressure)
                st.setNullableDouble(13, p.verticalAccuracy)
                st.setNullableDouble(14, p.speedAccuracy)
                st.setNullableDouble(15, p.bearingAccuracy)
                st.addBatch()
            }
            st.executeBatch()
        }
    }

    private fun insertSamples(c: Connection, userId: UUID, activity: Activity) {
        if (activity.samples.isEmpty()) return
        c.prepareStatement(
            """
            INSERT INTO sensor_samples (user_id, activity_id, ordinal, type, time, value)
            VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { st ->
            activity.samples.forEachIndexed { ordinal, s ->
                st.setUuid(1, userId)
                st.setUuid(2, activity.id)
                st.setInt(3, ordinal)
                st.setString(4, s.type.name)
                st.setInstant(5, s.time)
                st.setDouble(6, s.value)
                st.addBatch()
            }
            st.executeBatch()
        }
    }

    private fun upsertStats(c: Connection, userId: UUID, activityId: UUID, stats: ActivityStats) {
        c.prepareStatement(
            """
            INSERT INTO activity_stats (user_id, activity_id, algorithm_version, distance, elapsed_time,
                                        moving_time, average_speed, max_speed, elevation_gain,
                                        elevation_loss, segment_count, point_count, computed_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())
            ON CONFLICT (user_id, activity_id) DO UPDATE SET
                algorithm_version = EXCLUDED.algorithm_version,
                distance = EXCLUDED.distance,
                elapsed_time = EXCLUDED.elapsed_time,
                moving_time = EXCLUDED.moving_time,
                average_speed = EXCLUDED.average_speed,
                max_speed = EXCLUDED.max_speed,
                elevation_gain = EXCLUDED.elevation_gain,
                elevation_loss = EXCLUDED.elevation_loss,
                segment_count = EXCLUDED.segment_count,
                point_count = EXCLUDED.point_count,
                computed_at = EXCLUDED.computed_at
            """.trimIndent(),
        ).use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, activityId)
            st.setInt(3, Statistics.ALGORITHM_VERSION)
            st.setDouble(4, stats.distance)
            st.setDouble(5, stats.elapsedTime.toDouble(DurationUnit.SECONDS))
            st.setDouble(6, stats.movingTime.toDouble(DurationUnit.SECONDS))
            st.setDouble(7, stats.averageSpeed)
            st.setDouble(8, stats.maxSpeed)
            st.setDouble(9, stats.elevationGain)
            st.setDouble(10, stats.elevationLoss)
            st.setInt(11, stats.segmentCount)
            st.setInt(12, stats.pointCount)
            st.executeUpdate()
        }
    }

    /**
     * Writes route, bbox and preview from the filtered track ([Filters.default]): one LineString
     * per segment that keeps at least two fixes, collected into a MultiLineString. Segments are
     * never joined, so no line and no length crosses a recording gap. With no qualifying segment
     * all three are NULL.
     *
     * Coordinates are bound as `float8[]` parameters and assembled by PostGIS; no coordinate is
     * ever formatted into SQL text.
     *
     * The bbox is built with `ST_MakeEnvelope` rather than `ST_Envelope`, because the latter
     * returns a Point or a LineString for a degenerate route (a straight north-south line, say),
     * which the Polygon column would refuse.
     */
    private fun updateGeometry(c: Connection, userId: UUID, activity: Activity) {
        val lines = Filters.default(activity.type)
            .apply(activity.segments())
            .map { it.points }
            .filter { it.size >= 2 }
        val longitudes = lines.flatMap { line -> line.map { it.longitude } }
        val latitudes = lines.flatMap { line -> line.map { it.latitude } }
        val lineIndexes = lines.flatMapIndexed { index, line -> List(line.size) { index } }

        c.prepareStatement(
            """
            WITH fixes AS (
                SELECT lon, lat, line, ord
                FROM unnest(?::float8[], ?::float8[], ?::int[]) WITH ORDINALITY AS f(lon, lat, line, ord)
            ),
            lines AS (
                SELECT line, ST_MakeLine(ST_SetSRID(ST_MakePoint(lon, lat), 4326) ORDER BY ord) AS geom
                FROM fixes GROUP BY line
            ),
            route AS (
                SELECT ST_Multi(ST_Collect(geom ORDER BY line)) AS geom FROM lines
            ),
            simplified AS (
                SELECT geom, ST_Multi(ST_SimplifyPreserveTopology(geom, ?)) AS preview FROM route
            )
            UPDATE activities SET
                route = simplified.geom::geography,
                bbox = CASE WHEN simplified.geom IS NULL THEN NULL ELSE ST_MakeEnvelope(
                    ST_XMin(simplified.geom), ST_YMin(simplified.geom),
                    ST_XMax(simplified.geom), ST_YMax(simplified.geom), 4326) END,
                preview = CASE
                    WHEN simplified.preview IS NULL
                      OR ST_IsEmpty(simplified.preview)
                      OR ST_NumGeometries(simplified.preview) <> ST_NumGeometries(simplified.geom)
                    THEN simplified.geom
                    ELSE simplified.preview END
            FROM simplified
            WHERE activities.user_id = ? AND activities.id = ?
            """.trimIndent(),
        ).use { st ->
            st.setArray(1, c.createArrayOf("float8", longitudes.toTypedArray()))
            st.setArray(2, c.createArrayOf("float8", latitudes.toTypedArray()))
            st.setArray(3, c.createArrayOf("int4", lineIndexes.toTypedArray()))
            st.setDouble(4, PREVIEW_TOLERANCE)
            st.setUuid(5, userId)
            st.setUuid(6, activity.id)
            st.executeUpdate()
        }
    }

    // --- Reading ------------------------------------------------------------------------------

    private fun tombstoneTime(c: Connection, userId: UUID, id: UUID): Instant? =
        c.prepareStatement("SELECT deleted_at FROM activity_tombstones WHERE user_id = ? AND id = ?").use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, id)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInstant("deleted_at") else null }
        }

    /** The live activity's state, its content hash filled in if the row predates V5. */
    private fun readState(c: Connection, userId: UUID, id: UUID, forUpdate: Boolean = false): ActivityState? {
        val partial = c.prepareStatement(
            """
            SELECT id, seq, content_hash, start_time, end_time, name, notes, type, visibility, updated_at
            FROM activities WHERE user_id = ? AND id = ?
            """.trimIndent() + if (forUpdate) " FOR UPDATE" else "",
        ).use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, id)
            st.executeQuery().use { rs -> if (rs.next()) rs.toPartialState() else null }
        } ?: return null
        return if (partial.contentHash.isEmpty()) partial.copy(contentHash = ensureHash(c, userId, id)) else partial
    }

    /** A state from the current row; an empty [ActivityState.contentHash] means the column is NULL. */
    private fun ResultSet.toPartialState(): ActivityState = ActivityState(
        id = getUuid("id"),
        seq = getLong("seq"),
        contentHash = getString("content_hash").orEmpty(),
        startTime = getInstant("start_time"),
        endTime = getInstant("end_time"),
        metadata = ActivityMetadata(
            name = getString("name"),
            notes = getString("notes"),
            type = ActivityType.valueOf(getString("type")),
            visibility = checkNotNull(Visibility.byWireNameOrNull(getString("visibility"))),
            updatedAt = checkNotNull(getInstant("updated_at")),
        ),
    )

    private fun loadActivity(c: Connection, userId: UUID, state: ActivityState): Activity =
        loadActivity(c, userId, state.id, state.metadata.type, state.metadata.name)

    private fun loadActivity(c: Connection, userId: UUID, id: UUID, type: ActivityType, name: String): Activity {
        val points = c.prepareStatement(
            """
            SELECT time, latitude, longitude, altitude, accuracy, speed, bearing, pressure, segment_index,
                   vertical_accuracy, speed_accuracy, bearing_accuracy
            FROM raw_points WHERE user_id = ? AND activity_id = ? ORDER BY ordinal
            """.trimIndent(),
        ).use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, id)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            RawPoint(
                                latitude = rs.getDouble("latitude"),
                                longitude = rs.getDouble("longitude"),
                                altitude = rs.getNullableDouble("altitude"),
                                accuracy = rs.getNullableDouble("accuracy"),
                                time = requireNotNull(rs.getInstant("time")),
                                speed = rs.getNullableDouble("speed"),
                                bearing = rs.getNullableDouble("bearing"),
                                pressure = rs.getNullableDouble("pressure"),
                                segmentIndex = rs.getInt("segment_index"),
                                verticalAccuracy = rs.getNullableDouble("vertical_accuracy"),
                                speedAccuracy = rs.getNullableDouble("speed_accuracy"),
                                bearingAccuracy = rs.getNullableDouble("bearing_accuracy"),
                            ),
                        )
                    }
                }
            }
        }
        val samples = c.prepareStatement(
            """
            SELECT time, type, value FROM sensor_samples
            WHERE user_id = ? AND activity_id = ? ORDER BY ordinal
            """.trimIndent(),
        ).use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, id)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            SensorSample(
                                time = requireNotNull(rs.getInstant("time")),
                                type = SensorType.valueOf(rs.getString("type")),
                                value = rs.getDouble("value"),
                            ),
                        )
                    }
                }
            }
        }
        return Activity(id = id, type = type, name = name, points = points, samples = samples)
    }

    companion object {
        /** `activities.name` limit in V1, in characters. */
        const val MAX_NAME_LENGTH: Int = SyncLimits.MAX_NAME_LENGTH

        /**
         * Douglas-Peucker tolerance for the preview, in degrees. 1e-4° is about 11 m of latitude
         * and about 7 m of longitude at 49°N: invisible at the zoom a list thumbnail or an
         * overview map uses, while a typical 1 Hz ride drops most of its vertices. A segment
         * shorter than the tolerance keeps its two endpoints, and if simplification would ever
         * lose a segment the unsimplified route is stored instead, so a preview always has one
         * line per route line.
         */
        const val PREVIEW_TOLERANCE: Double = 1e-4

        /** First key of the per-user advisory lock: "TLSY", so it collides with nothing else. */
        private const val LOCK_NAMESPACE: Int = 0x544C5359
    }
}
