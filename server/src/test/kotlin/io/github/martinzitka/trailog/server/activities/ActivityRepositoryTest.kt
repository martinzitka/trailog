package io.github.martinzitka.trailog.server.activities

import io.github.martinzitka.trailog.core.geo.Geo
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.model.SensorSample
import io.github.martinzitka.trailog.core.model.SensorType
import io.github.martinzitka.trailog.core.stats.Statistics
import io.github.martinzitka.trailog.core.sync.ContentHash
import io.github.martinzitka.trailog.server.support.T0
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.activity
import io.github.martinzitka.trailog.server.support.heartRate
import io.github.martinzitka.trailog.server.support.insertUser
import io.github.martinzitka.trailog.server.support.queryLong
import io.github.martinzitka.trailog.server.support.queryOne
import io.github.martinzitka.trailog.server.support.store
import io.github.martinzitka.trailog.server.support.straightRun
import io.github.martinzitka.trailog.server.support.toSync
import kotlinx.datetime.Instant
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ActivityRepositoryTest {
    private val ds = TestDatabase.dataSource
    private val repo = ActivityRepository(ds)
    private val now = T0 + 3.minutes

    private fun count(table: String, user: UUID, id: UUID): Long {
        val sql = when (table) {
            "raw_points" -> "SELECT count(*) FROM raw_points WHERE user_id = ? AND activity_id = ?"
            "sensor_samples" -> "SELECT count(*) FROM sensor_samples WHERE user_id = ? AND activity_id = ?"
            "activity_stats" -> "SELECT count(*) FROM activity_stats WHERE user_id = ? AND activity_id = ?"
            "activities" -> "SELECT count(*) FROM activities WHERE user_id = ? AND id = ?"
            else -> error("unknown table")
        }
        return ds.queryLong(sql, user, id)
    }

    private fun geometry(sql: String, user: UUID, id: UUID): Any? = ds.queryOne(sql, user, id)

    // --- Round trip -------------------------------------------------------------------------

    @Test
    fun `stored points and samples come back exactly as given`() {
        val user = ds.insertUser()
        val run = straightRun(49.1951234, 16.6078765, count = 5)
        val points = listOf(
            run[0],
            run[2], // out of order
            run[1],
            run[1], // duplicate
            run[3].copy(
                altitude = null, accuracy = null, speed = null, bearing = null, pressure = null,
                verticalAccuracy = null, speedAccuracy = null, bearingAccuracy = null,
            ),
            run[4].copy(segmentIndex = 2), // segment indexes need not be contiguous
        )
        val samples = listOf(
            SensorSample(T0 + 2.seconds, SensorType.HEART_RATE, 131.0),
            SensorSample(T0, SensorType.CADENCE, 88.0),
            SensorSample(T0 + 2.seconds, SensorType.HEART_RATE, 131.0),
            SensorSample(T0 + 1.seconds, SensorType.POWER, 212.5),
        )
        val stored = activity(points, samples, type = ActivityType.MOUNTAIN_BIKING, name = "Ride – ěščř")

        repo.store(user, stored, now)

        assertEquals(stored, repo.find(user, stored.id))
    }

    @Test
    fun `an activity with no points round trips`() {
        val user = ds.insertUser()
        val empty = activity(emptyList(), name = "")
        repo.store(user, empty, now)
        assertEquals(empty, repo.find(user, empty.id))
        val summary = repo.summaries(user).single()
        assertNull(summary.startTime)
        assertEquals(0, summary.stats?.pointCount)
    }

    @Test
    fun `find returns null for an unknown id`() {
        assertNull(repo.find(ds.insertUser(), UUID.randomUUID()))
    }

    @Test
    fun `storing the same activity twice leaves the same rows`() {
        val user = ds.insertUser()
        val a = activity(straightRun(49.19, 16.60, count = 30), heartRate(30))
        assertTrue(repo.store(user, a, now) is PutResult.Created)
        val first = repo.summaries(user)
        assertTrue(repo.store(user, a, now) is PutResult.Existing)

        assertEquals(30, count("raw_points", user, a.id))
        assertEquals(30, count("sensor_samples", user, a.id))
        assertEquals(1, count("activity_stats", user, a.id))
        assertEquals(1, count("activities", user, a.id))
        assertEquals(first, repo.summaries(user))
        assertEquals(a, repo.find(user, a.id))
    }

    @Test
    fun `raw data is write-once - different points are a conflict and change nothing`() {
        val user = ds.insertUser()
        val a = activity(straightRun(49.19, 16.60, count = 30), heartRate(30))
        repo.store(user, a, now)
        val shorter = a.copy(points = a.points.take(10), samples = emptyList(), name = "Renamed")

        assertEquals(PutResult.Conflict, repo.store(user, shorter, now + 1.minutes))
        assertEquals(PutResult.Conflict, repo.store(user, a.copy(samples = emptyList()), now + 1.minutes))

        assertEquals(a, repo.find(user, a.id))
        assertEquals(30, count("sensor_samples", user, a.id))
        assertEquals(30, repo.summaries(user).single().stats?.pointCount)
    }

    @Test
    fun `the stored copy hashes as the upload did, sub-microsecond digits and all`() {
        val user = ds.insertUser()
        val run = straightRun(49.19, 16.60, count = 5)
        val nanos = run.mapIndexed { i, p -> p.copy(time = Instant.fromEpochSeconds(p.time.epochSeconds, 123_456_789 + i)) }
        val a = activity(nanos, heartRate(3))
        val created = repo.put(user, a.toSync(now)) as PutResult.Created
        assertEquals(ContentHash.of(a.points, a.samples), created.state.contentHash)

        val stored = repo.find(user, a.id)!!
        assertEquals(created.state.contentHash, ContentHash.of(stored.points, stored.samples))
        assertEquals(Instant.fromEpochSeconds(run[0].time.epochSeconds, 123_456_000), stored.points[0].time)
        // A retry of the very same nanosecond upload is the same upload.
        assertTrue(repo.put(user, a.toSync(now)) is PutResult.Existing)
    }

    @Test
    fun `a row stored before V5 gets its hash computed when first needed`() {
        val user = ds.insertUser()
        val a = activity(straightRun(49.19, 16.60, count = 10))
        repo.store(user, a, now)
        val seq = ds.queryLong("SELECT seq FROM activities WHERE user_id = ? AND id = ?", user, a.id)
        ds.connection.use { c ->
            c.prepareStatement("UPDATE activities SET content_hash = NULL WHERE user_id = ? AND id = ?").use {
                it.setObject(1, user)
                it.setObject(2, a.id)
                it.executeUpdate()
            }
        }
        val change = repo.changes(user, 0, 10).single()
        assertEquals(ContentHash.of(a.points, a.samples), change.state!!.contentHash)
        assertEquals(change.state.contentHash, ds.queryOne("SELECT content_hash FROM activities WHERE user_id = ? AND id = ?", user, a.id))
        assertEquals(seq, ds.queryLong("SELECT seq FROM activities WHERE user_id = ? AND id = ?", user, a.id))
        assertTrue(repo.store(user, a, now) is PutResult.Existing)
    }

    @Test
    fun `summaries carry metadata and stats, newest first`() {
        val user = ds.insertUser()
        val older = activity(straightRun(49.19, 16.60, count = 20, start = T0), name = "older")
        val newer = activity(straightRun(49.19, 16.60, count = 20, start = T0 + 60.minutes), name = "newer")
        repo.store(user, older, now)
        repo.store(user, newer, now)

        val summaries = repo.summaries(user)
        assertEquals(listOf("newer", "older"), summaries.map { it.name })
        val s = summaries.first()
        assertEquals(newer.id, s.id)
        assertEquals(ActivityType.CYCLING, s.type)
        assertEquals(newer.points.first().time, s.startTime)
        assertEquals(newer.points.last().time, s.endTime)
        assertEquals(Statistics.compute(newer).distance, s.stats!!.distance, 1e-9)
        assertEquals(19.seconds, s.stats.elapsedTime)
    }

    @Test
    fun `statistics are cached with the current algorithm version`() {
        val user = ds.insertUser()
        val a = activity(straightRun(49.19, 16.60, count = 60))
        repo.store(user, a, now)

        val summary = repo.summaries(user).single()
        assertEquals(Statistics.ALGORITHM_VERSION, summary.statsVersion)
        assertEquals(Statistics.compute(a), summary.stats)
    }

    @Test
    fun `delete purges everything, keeps a tombstone and the first time`() {
        val user = ds.insertUser()
        val a = activity(straightRun(49.19, 16.60, count = 10), heartRate(10))
        repo.store(user, a, now)

        repo.delete(user, a.id, now + 1.minutes)
        repo.delete(user, a.id, now + 2.minutes)
        assertEquals(now + 1.minutes, repo.tombstone(user, a.id))
        assertNull(repo.find(user, a.id))
        assertTrue(repo.summaries(user).isEmpty())
        for (table in listOf("activities", "raw_points", "sensor_samples", "activity_stats")) {
            assertEquals(0, count(table, user, a.id), table)
        }

        // Re-storing (a stale device's upload) does not resurrect it.
        assertEquals(PutResult.Gone, repo.store(user, a, now + 3.minutes))
        assertNull(repo.find(user, a.id))

        // An id never uploaded is tombstoned all the same.
        val never = UUID.randomUUID()
        repo.delete(user, never, now)
        assertEquals(now, repo.tombstone(user, never))
        assertEquals(PutResult.Gone, repo.store(user, activity(emptyList(), id = never), now))
    }

    @Test
    fun `invalid input is rejected before reaching the database`() {
        val user = ds.insertUser()
        val good = straightRun(49.19, 16.60, count = 3)
        val bad = listOf(
            activity(good + good[0].copy(latitude = 90.5)),
            activity(good + good[0].copy(longitude = Double.NaN)),
            activity(good + good[0].copy(segmentIndex = -1)),
            activity(good, samples = listOf(SensorSample(T0, SensorType.POWER, Double.POSITIVE_INFINITY))),
            activity(good, name = "x".repeat(ActivityRepository.MAX_NAME_LENGTH + 1)),
        )
        for (a in bad) {
            assertFailsWith<IllegalArgumentException> { repo.store(user, a, now) }
            assertNull(repo.find(user, a.id))
        }
        val long = activity(good)
        assertFailsWith<IllegalArgumentException> { repo.put(user, long.toSync(now, notes = "x".repeat(10_001))) }
        assertNull(repo.find(user, long.id))
    }

    // --- Tenancy ----------------------------------------------------------------------------

    @Test
    fun `another user cannot find, list or delete an activity`() {
        val alice = ds.insertUser()
        val bob = ds.insertUser()
        val a = activity(straightRun(49.19, 16.60, count = 10))
        repo.store(alice, a, now)

        assertNull(repo.find(bob, a.id))
        assertTrue(repo.summaries(bob).isEmpty())
        repo.delete(bob, a.id, now)

        assertEquals(a, repo.find(alice, a.id))
        assertNull(repo.tombstone(alice, a.id))
        assertEquals(10, count("raw_points", alice, a.id))
    }

    @Test
    fun `the same id stored by another user is a separate activity`() {
        val alice = ds.insertUser()
        val bob = ds.insertUser()
        val id = UUID.randomUUID()
        val alices = activity(straightRun(49.19, 16.60, count = 10), heartRate(10), id = id, name = "Alice's")
        val bobs = activity(straightRun(50.08, 14.42, count = 4), id = id, name = "Bob's")
        repo.store(alice, alices, now)
        val aliceSummaries = repo.summaries(alice)

        repo.store(bob, bobs, now + 1.minutes)
        assertEquals(bobs, repo.find(bob, id))
        assertEquals(4, count("raw_points", bob, id))
        repo.delete(bob, id, now + 2.minutes)

        assertEquals(alices, repo.find(alice, id))
        assertEquals(aliceSummaries, repo.summaries(alice))
        assertNull(repo.find(bob, id))
        assertEquals(10, count("raw_points", alice, id))
        assertEquals(0, count("raw_points", bob, id))
        val routeOf = "SELECT ST_AsText(route) FROM activities WHERE user_id = ? AND id = ?"
        assertTrue((geometry(routeOf, alice, id) as String).contains("16.6"))
    }

    // --- Geometry ---------------------------------------------------------------------------

    @Test
    fun `route has one line per segment and no length across the gap`() {
        val user = ds.insertUser()
        val first = straightRun(49.19, 16.60, count = 120, segmentIndex = 0)
        // Resumed ten minutes later, about 3 km away: a line across the gap would add ~3 km.
        val second = straightRun(49.21, 16.63, count = 120, start = T0 + 10.minutes, segmentIndex = 1)
        val a = activity(first + second)
        repo.store(user, a, now)

        val lines = geometry(
            "SELECT ST_NumGeometries(route::geometry) FROM activities WHERE user_id = ? AND id = ?", user, a.id,
        )
        assertEquals(2, lines)

        fun length(points: List<RawPoint>) =
            points.zipWithNext { p, q -> Geo.haversine(p.latitude, p.longitude, q.latitude, q.longitude) }.sum()
        val expected = length(first) + length(second)
        val gap = Geo.haversine(first.last().latitude, first.last().longitude, second[0].latitude, second[0].longitude)
        assertTrue(gap > 2000.0)

        val route = geometry("SELECT ST_Length(route) FROM activities WHERE user_id = ? AND id = ?", user, a.id)
            as Double
        assertEquals(expected, route, expected * 0.01)

        assertEquals(
            "ST_Polygon",
            geometry("SELECT ST_GeometryType(bbox) FROM activities WHERE user_id = ? AND id = ?", user, a.id),
        )
        assertEquals(
            2,
            geometry("SELECT ST_NumGeometries(preview) FROM activities WHERE user_id = ? AND id = ?", user, a.id),
        )
        val previewPoints = geometry("SELECT ST_NPoints(preview) FROM activities WHERE user_id = ? AND id = ?", user, a.id)
            as Int
        assertTrue(previewPoints < 240, "a straight run simplifies, was $previewPoints")
    }

    @Test
    fun `geometry is built from the filtered track`() {
        val user = ds.insertUser()
        val kept = straightRun(49.19, 16.60, count = 30, segmentIndex = 0)
        // Every fix in this segment is too inaccurate to trust, so it contributes no line.
        val dropped = straightRun(49.25, 16.70, count = 30, start = T0 + 5.minutes, segmentIndex = 1)
            .map { it.copy(accuracy = 500.0) }
        // One accepted fix is not a line either.
        val lonely = straightRun(49.30, 16.80, count = 1, start = T0 + 10.minutes, segmentIndex = 2)
        val a = activity(kept + dropped + lonely)
        repo.store(user, a, now)

        assertEquals(
            1,
            geometry("SELECT ST_NumGeometries(route::geometry) FROM activities WHERE user_id = ? AND id = ?", user, a.id),
        )
        // The raw points are all stored regardless.
        assertEquals(61, count("raw_points", user, a.id))
    }

    @Test
    fun `an activity with fewer than two fixes has no geometry`() {
        val user = ds.insertUser()
        for (points in listOf(emptyList(), straightRun(49.19, 16.60, count = 1))) {
            val a = activity(points)
            repo.store(user, a, now)
            val allNull = geometry(
                """
                SELECT route IS NULL AND bbox IS NULL AND preview IS NULL
                FROM activities WHERE user_id = ? AND id = ?
                """.trimIndent(),
                user,
                a.id,
            )
            assertEquals(true, allNull)
        }
    }

    @Test
    fun `a degenerate or tiny route still gets a polygon bbox and a full preview`() {
        val user = ds.insertUser()
        // Due north: ST_Envelope would return a LineString here.
        val north = activity(straightRun(49.19, 16.60, count = 10, bearing = 0.0))
        // Two fixes half a metre apart, far below the simplification tolerance.
        val tiny = activity(straightRun(49.19, 16.60, count = 2, speed = 0.5))
        for (a in listOf(north, tiny)) {
            repo.store(user, a, now)
            assertEquals(
                "ST_Polygon",
                geometry("SELECT ST_GeometryType(bbox) FROM activities WHERE user_id = ? AND id = ?", user, a.id),
            )
            assertEquals(
                1,
                geometry("SELECT ST_NumGeometries(preview) FROM activities WHERE user_id = ? AND id = ?", user, a.id),
            )
            val npoints = geometry("SELECT ST_NPoints(preview) FROM activities WHERE user_id = ? AND id = ?", user, a.id)
                as Int
            assertTrue(npoints >= 2)
        }
    }
}
