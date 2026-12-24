package io.github.martinzitka.trailog.server.sync

import io.github.martinzitka.trailog.core.sync.ActivityStateDto
import io.github.martinzitka.trailog.core.sync.SyncJson
import io.github.martinzitka.trailog.server.support.CoordinateLeaks
import io.github.martinzitka.trailog.server.support.T0
import io.github.martinzitka.trailog.server.support.activity
import io.github.martinzitka.trailog.server.support.captureLogs
import io.github.martinzitka.trailog.server.support.changes
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.deleteActivity
import io.github.martinzitka.trailog.server.support.getActivity
import io.github.martinzitka.trailog.server.support.heartRate
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.patchActivity
import io.github.martinzitka.trailog.server.support.putActivity
import io.github.martinzitka.trailog.server.support.putActivityRaw
import io.github.martinzitka.trailog.server.support.straightRun
import io.github.martinzitka.trailog.server.support.syncBody
import io.github.martinzitka.trailog.server.support.uploadOf
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Coordinates never reach a log line (CLAUDE.md) — the HTTP-level check M3.2 deferred to sync.
 * A whole sync session runs with every log event captured, through success paths and every error
 * path, and neither the logs nor any error body may contain a coordinate in any common formatting
 * ([CoordinateLeaks]: three or more decimals, truncated or rounded, point or comma).
 */
class SyncLogScrubbingTest {
    private val latitude = 49.1951234
    private val longitude = 16.6078765

    private val track = straightRun(latitude, longitude, count = 300)

    /** The invalid values sent below, which an error path might be tempted to quote. */
    private val badLatitude = 91.1951234
    private val badLongitude = 16.6078765

    private val coordinates = track.flatMap { listOf(it.latitude, it.longitude) }.distinct() + badLatitude + badLongitude

    @Test
    fun `a sync session logs no coordinate, on any path`() {
        val errorBodies = mutableListOf<String>()
        suspend fun HttpResponse.keepErrorBody() = also { if (status.value >= 400) errorBodies += bodyAsText() }

        val logs = captureLogs {
            withServer {
                val user = createTestUser()
                val access = client.loginMobile(user).access
                val a = activity(track, heartRate(300), id = UUID.randomUUID())

                // Upload, gzip and plain, then retry, then a conflicting re-upload.
                val created = client.putActivity(access, a.id, uploadOf(a, T0 + 1.minutes), gzip = true)
                assertEquals(HttpStatusCode.Created, created.status)
                client.putActivity(access, a.id, uploadOf(a, T0 + 1.minutes)).keepErrorBody()
                val moved = a.copy(points = a.points.map { it.copy(latitude = it.latitude + 1e-7) })
                assertEquals(HttpStatusCode.Conflict, client.putActivity(access, a.id, uploadOf(moved)).keepErrorBody().status)

                // Download, edit, feed.
                client.getActivity(access, a.id).keepErrorBody()
                val state = created.syncBody<ActivityStateDto>()
                client.patchActivity(access, a.id, state.metadata.copy(name = "Renamed", updatedAt = T0 + 2.minutes)).keepErrorBody()
                client.changes(access).keepErrorBody()

                // Invalid uploads: a coordinate out of range, a non-finite value, malformed JSON
                // with coordinates near the error, a type this build does not know.
                val other = UUID.randomUUID()
                val outOfRange = uploadOf(a.copy(id = other)).let { dto ->
                    dto.copy(points = dto.points + dto.points.last().copy(latitude = badLatitude, longitude = badLongitude))
                }
                assertEquals(HttpStatusCode.BadRequest, client.putActivity(access, other, outOfRange).keepErrorBody().status)
                val nan = """{"metadata":{"name":"x","type":"CYCLING","updatedAt":"2026-01-01T00:00:00Z"},""" +
                    """"points":[{"time":"2026-01-01T00:00:00Z","latitude":$badLatitude,"longitude":NaN}]}"""
                assertEquals(HttpStatusCode.BadRequest, client.putActivityRaw(access, other.toString(), nan.encodeToByteArray()).keepErrorBody().status)
                val truncated = SyncJson.encodeToString(uploadOf(a.copy(id = other))).let { it.substring(0, it.length / 2) }
                assertEquals(HttpStatusCode.BadRequest, client.putActivityRaw(access, other.toString(), truncated.encodeToByteArray()).keepErrorBody().status)
                val wrongShape = """{"metadata":{"name":"x","type":"CYCLING","updatedAt":"2026-01-01T00:00:00Z"},""" +
                    """"points":[{"time":"2026-01-01T00:00:00Z","latitude":"$badLatitude","longitude":$badLongitude}]}"""
                assertEquals(HttpStatusCode.BadRequest, client.putActivityRaw(access, other.toString(), wrongShape.encodeToByteArray()).keepErrorBody().status)
                val badGzip = client.putActivityRaw(access, other.toString(), truncated.encodeToByteArray(), contentEncoding = "gzip")
                assertEquals(HttpStatusCode.BadRequest, badGzip.keepErrorBody().status)

                // Delete, then the 410s and 404s that follow.
                client.deleteActivity(access, a.id, T0 + 3.minutes).keepErrorBody()
                assertEquals(HttpStatusCode.Gone, client.getActivity(access, a.id).keepErrorBody().status)
                assertEquals(HttpStatusCode.Gone, client.putActivity(access, a.id, uploadOf(a)).keepErrorBody().status)
                assertEquals(HttpStatusCode.NotFound, client.getActivity(access, other).keepErrorBody().status)
                client.changes(access, since = "$latitude").keepErrorBody()
            }
        }

        // The capture saw the session, so a clean result is not a vacuous one.
        assertTrue(logs.any { "PUT /api/v1/activities/" in it && "-> 201" in it }, logs.joinToString("\n"))
        assertTrue(logs.any { "-> 400" in it }, logs.joinToString("\n"))
        assertTrue(logs.any { "-> 409" in it }, logs.joinToString("\n"))
        assertTrue(logs.any { "GET /api/v1/sync/changes" in it }, logs.joinToString("\n"))
        assertTrue(errorBodies.size >= 9, errorBodies.toString())

        CoordinateLeaks.assertNone(logs, coordinates)
        CoordinateLeaks.assertNone(errorBodies, coordinates)
    }
}
