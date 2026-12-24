package io.github.martinzitka.trailog.server.activities

import io.github.martinzitka.trailog.core.filter.Filters
import io.github.martinzitka.trailog.core.model.Activity
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.model.SensorType
import io.github.martinzitka.trailog.core.stats.ActivityStats
import io.github.martinzitka.trailog.core.stats.Statistics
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
 * @property deletedAt the tombstone time, or null for a live activity.
 */
data class ActivitySummary(
    val id: UUID,
    val type: ActivityType,
    val name: String,
    val startTime: Instant?,
    val endTime: Instant?,
    val stats: ActivityStats?,
    val statsVersion: Int?,
    val deletedAt: Instant?,
)

/**
 * Activities, their raw points and sensor samples, cached statistics and derived geometry
 * (ADR 0028).
 *
 * **Tenant-scoped by construction.** Every method takes the authenticated user's id first, and
 * every statement filters on it. There is no way to read or write a row without one. An id that
 * exists only under another user behaves exactly like an id that does not exist.
 *
 * **Raw points are stored exactly as given** (CLAUDE.md): in their uploaded order, keyed by their
 * position in [Activity.points], with duplicates and out-of-order fixes kept. Readers sort and
 * dedupe. Only the derived geometry is computed from a filtered view.
 *
 * Timestamps go through `timestamptz`, which keeps microseconds: an instant with finer digits
 * comes back rounded to the microsecond.
 */
class ActivityRepository(private val dataSource: DataSource) {

    /**
     * Inserts or replaces [activity] under [userId], in one transaction: the activity row, all its
     * raw points and sensor samples, its statistics (computed by `:core`) and its geometry.
     * Storing the same activity again leaves the same rows, so a retried upload is harmless. A
     * tombstone set by [markDeleted] is left as it is.
     *
     * Input is validated before anything reaches the database, so a bad value fails here with an
     * [IllegalArgumentException] that names the field and never the value. A database error
     * message would quote the failing row, coordinates included.
     */
    fun store(userId: UUID, activity: Activity, updatedAt: Instant) {
        validate(activity)
        val stats = Statistics.compute(activity)
        val times = activity.points.map { it.time }
        dataSource.transaction { c ->
            upsertActivity(c, userId, activity, times.minOrNull(), times.maxOrNull(), updatedAt)
            replacePoints(c, userId, activity)
            replaceSamples(c, userId, activity)
            upsertStats(c, userId, activity.id, stats)
            updateGeometry(c, userId, activity)
        }
    }

    /**
     * The activity [id] of [userId] rebuilt from its rows, points and samples in stored order, or
     * null if this user has none by that id. A tombstoned activity is still returned: its raw data
     * is kept. [summaries] carries the tombstone.
     */
    fun find(userId: UUID, id: UUID): Activity? = dataSource.connection.use { c ->
        val header = c.prepareStatement(
            "SELECT type, name FROM activities WHERE user_id = ? AND id = ?",
        ).use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, id)
            st.executeQuery().use { rs ->
                if (!rs.next()) return null
                ActivityType.valueOf(rs.getString("type")) to rs.getString("name")
            }
        }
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
        Activity(id = id, type = header.first, name = header.second, points = points, samples = samples)
    }

    /** All of [userId]'s activities, tombstoned ones included, newest start first. */
    fun summaries(userId: UUID): List<ActivitySummary> = dataSource.connection.use { c ->
        c.prepareStatement(
            """
            SELECT a.id, a.type, a.name, a.start_time, a.end_time, a.deleted_at,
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
                                deletedAt = rs.getInstant("deleted_at"),
                            ),
                        )
                    }
                }
            }
        }
    }

    /**
     * Tombstones [userId]'s activity [id] at [at]. Returns false if this user has no such
     * activity. Tombstoning twice keeps the first time. Nothing is removed: the delete reaches
     * other devices by sync, and raw data is kept until the account itself is deleted.
     */
    fun markDeleted(userId: UUID, id: UUID, at: Instant): Boolean = dataSource.connection.use { c ->
        c.prepareStatement(
            "UPDATE activities SET deleted_at = COALESCE(deleted_at, ?) WHERE user_id = ? AND id = ?",
        ).use { st ->
            st.setInstant(1, at)
            st.setUuid(2, userId)
            st.setUuid(3, id)
            st.executeUpdate() == 1
        }
    }

    private fun validate(activity: Activity) {
        require(activity.name.codePointLength() <= MAX_NAME_LENGTH) { "name is too long" }
        // Messages name the field, never the value: an exception message can end up in a log.
        activity.points.forEach { p ->
            require(p.latitude in -90.0..90.0) { "latitude out of range" }
            require(p.longitude in -180.0..180.0) { "longitude out of range" }
            require(p.segmentIndex >= 0) { "segmentIndex must not be negative" }
        }
        activity.samples.forEach { s ->
            require(s.value.isFinite()) { "sample value must be finite" }
        }
    }

    private fun upsertActivity(
        c: Connection,
        userId: UUID,
        activity: Activity,
        start: Instant?,
        end: Instant?,
        updatedAt: Instant,
    ) {
        c.prepareStatement(
            """
            INSERT INTO activities (user_id, id, type, name, start_time, end_time, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id, id) DO UPDATE SET
                type = EXCLUDED.type,
                name = EXCLUDED.name,
                start_time = EXCLUDED.start_time,
                end_time = EXCLUDED.end_time,
                updated_at = EXCLUDED.updated_at
            """.trimIndent(),
        ).use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, activity.id)
            st.setString(3, activity.type.name)
            st.setString(4, activity.name)
            st.setInstant(5, start)
            st.setInstant(6, end)
            st.setInstant(7, updatedAt)
            st.executeUpdate()
        }
    }

    private fun replacePoints(c: Connection, userId: UUID, activity: Activity) {
        deleteChildren(c, "DELETE FROM raw_points WHERE user_id = ? AND activity_id = ?", userId, activity.id)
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

    private fun replaceSamples(c: Connection, userId: UUID, activity: Activity) {
        deleteChildren(c, "DELETE FROM sensor_samples WHERE user_id = ? AND activity_id = ?", userId, activity.id)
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

    private fun deleteChildren(c: Connection, sql: String, userId: UUID, activityId: UUID) {
        c.prepareStatement(sql).use { st ->
            st.setUuid(1, userId)
            st.setUuid(2, activityId)
            st.executeUpdate()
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

    companion object {
        /** `activities.name` limit in V1, in characters. */
        const val MAX_NAME_LENGTH: Int = 256

        /**
         * Douglas-Peucker tolerance for the preview, in degrees. 1e-4° is about 11 m of latitude
         * and about 7 m of longitude at 49°N: invisible at the zoom a list thumbnail or an
         * overview map uses, while a typical 1 Hz ride drops most of its vertices. A segment
         * shorter than the tolerance keeps its two endpoints, and if simplification would ever
         * lose a segment the unsimplified route is stored instead, so a preview always has one
         * line per route line.
         */
        const val PREVIEW_TOLERANCE: Double = 1e-4
    }
}
