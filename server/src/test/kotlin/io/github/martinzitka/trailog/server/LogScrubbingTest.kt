package io.github.martinzitka.trailog.server

import io.github.martinzitka.trailog.server.activities.ActivityRepository
import io.github.martinzitka.trailog.server.http.scrubbedTrace
import io.github.martinzitka.trailog.server.privacy.PrivacyZone
import io.github.martinzitka.trailog.server.privacy.PrivacyZoneRepository
import io.github.martinzitka.trailog.server.support.CoordinateLeaks
import io.github.martinzitka.trailog.server.support.T0
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.activity
import io.github.martinzitka.trailog.server.support.captureLogs
import io.github.martinzitka.trailog.server.support.heartRate
import io.github.martinzitka.trailog.server.support.insertUser
import io.github.martinzitka.trailog.server.support.store
import io.github.martinzitka.trailog.server.support.straightRun
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * Coordinates never reach a log line (CLAUDE.md), on the success path or the failure path.
 *
 * This is the storage-level check. [captureLogs] and [CoordinateLeaks] are shared with
 * `SyncLogScrubbingTest`, which runs a whole sync session through HTTP under the same assertion.
 */
class LogScrubbingTest {
    private val ds = TestDatabase.dataSource
    private val activities = ActivityRepository(ds)
    private val zones = PrivacyZoneRepository(ds)

    private val latitude = 49.1951234
    private val longitude = 16.6078765

    /** Every coordinate of the track, not just the start: a leak may quote any fix. */
    private val track = straightRun(latitude, longitude, count = 300)
    private val coordinates = track.flatMap { listOf(it.latitude, it.longitude) }.distinct()

    @Test
    fun `the coordinate detector finds what it should and nothing else`() {
        val found = listOf(
            "Failing row contains (49.1951234, 16.6078765)",
            "lat=49.195 lon=16.608",
            "POINT(16,6078 49,1951)",
            "at -49.1951",
        )
        for (line in found) {
            assertTrue(CoordinateLeaks.find(line, listOf(latitude, longitude)).isNotEmpty(), line)
        }
        val clean = listOf(
            "149.1951",
            "49.19",
            "id 3f2a49195e",
            "POST /api/v1/activities -> 200",
        )
        for (line in clean) {
            assertTrue(CoordinateLeaks.find(line, listOf(latitude, longitude)).isEmpty(), line)
        }
    }

    @Test
    fun `storing and reading an activity logs no coordinate`() {
        val logs = captureLogs {
            val user = ds.insertUser()
            val a = activity(track, heartRate(300))
            activities.store(user, a, T0 + 10.minutes)
            assertEquals(a, activities.find(user, a.id))
            activities.summaries(user)
            activities.delete(user, a.id, T0 + 11.minutes)

            val zone = PrivacyZone(UUID.randomUUID(), "Home", latitude, longitude, 150.0)
            zones.create(user, zone)
            zones.list(user)
            zones.zonesContaining(user, latitude, longitude)
            LoggerFactory.getLogger(javaClass).info("stored {} and {}", a.id, zone)
        }
        // The probe line proves the capture is live, so an empty result is not a false pass.
        assertTrue(logs.any { "stored" in it }, logs.joinToString("\n"))
        CoordinateLeaks.assertNone(logs, coordinates)
    }

    @Test
    fun `failed stores log no coordinate and their exceptions carry none`() {
        val failures = mutableListOf<Throwable>()
        val logs = captureLogs {
            val user = ds.insertUser()

            // Rejected by validation: the message names the field, not the value.
            val outOfRange = activity(track + track.last().copy(latitude = 91.1951234))
            failures.add(assertFailsWith<IllegalArgumentException> { activities.store(user, outOfRange, T0) })

            // Rejected by the database: a user that does not exist fails the foreign key.
            val orphan = activity(track)
            failures.add(assertFailsWith<SQLException> { activities.store(UUID.randomUUID(), orphan, T0) })

            // The way it will be logged once it reaches an HTTP handler.
            failures.forEach { LoggerFactory.getLogger(javaClass).error("store failed\n{}", scrubbedTrace(it)) }
        }
        CoordinateLeaks.assertNone(logs, coordinates + 91.1951234)
        val messages = failures.flatMap { generateSequence(it) { e -> e.cause }.map { e -> e.toString() }.toList() }
        CoordinateLeaks.assertNone(messages, coordinates + 91.1951234)
    }

    @Test
    fun `postgres quotes coordinates in errors, and the scrubbed trace drops them`() {
        // Why the repository validates before writing: a constraint violation on raw_points puts
        // the whole failing row, coordinates included, into the exception message.
        val user = ds.insertUser()
        val a = activity(straightRun(latitude, longitude, count = 2))
        activities.store(user, a, T0)
        val error = try {
            ds.connection.use { c ->
                c.prepareStatement(
                    """
                    INSERT INTO raw_points (user_id, activity_id, ordinal, segment_index, time, latitude, longitude)
                    VALUES (?, ?, 99, -1, now(), ?, ?)
                    """.trimIndent(),
                ).use { st ->
                    st.setObject(1, user)
                    st.setObject(2, a.id)
                    st.setDouble(3, latitude)
                    st.setDouble(4, longitude)
                    st.executeUpdate()
                }
            }
            fail("the CHECK constraint should have refused the row")
        } catch (e: SQLException) {
            e
        }
        assertTrue(CoordinateLeaks.find(error.message.orEmpty(), listOf(latitude, longitude)).isNotEmpty())
        CoordinateLeaks.assertNone(listOf(scrubbedTrace(error)), listOf(latitude, longitude))
    }
}
