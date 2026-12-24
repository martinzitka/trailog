package io.github.martinzitka.trailog.server.sync

import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.stats.Statistics
import io.github.martinzitka.trailog.core.sync.ActivityDownloadDto
import io.github.martinzitka.trailog.core.sync.ActivityStateDto
import io.github.martinzitka.trailog.core.sync.ContentHash
import io.github.martinzitka.trailog.core.sync.SyncJson
import io.github.martinzitka.trailog.core.sync.SyncValidation
import io.github.martinzitka.trailog.server.activities.ActivityRepository
import io.github.martinzitka.trailog.server.support.MutableClock
import io.github.martinzitka.trailog.server.support.T0
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.activity
import io.github.martinzitka.trailog.server.support.assertSyncError
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.deleteActivity
import io.github.martinzitka.trailog.server.support.getActivity
import io.github.martinzitka.trailog.server.support.gzip
import io.github.martinzitka.trailog.server.support.heartRate
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.patchActivity
import io.github.martinzitka.trailog.server.support.putActivity
import io.github.martinzitka.trailog.server.support.putActivityRaw
import io.github.martinzitka.trailog.server.support.queryLong
import io.github.martinzitka.trailog.server.support.straightRun
import io.github.martinzitka.trailog.server.support.syncBody
import io.github.martinzitka.trailog.server.support.uploadOf
import io.github.martinzitka.trailog.server.support.testConfig
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.toKotlinInstant
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The sync endpoints of ADR 0032, one status code at a time. */
class SyncRoutesTest {
    private val ds = TestDatabase.dataSource
    private val repo = ActivityRepository(ds)

    private fun count(table: String, user: UUID, id: UUID): Long = when (table) {
        "activities" -> ds.queryLong("SELECT count(*) FROM activities WHERE user_id = ? AND id = ?", user, id)
        "raw_points" -> ds.queryLong("SELECT count(*) FROM raw_points WHERE user_id = ? AND activity_id = ?", user, id)
        "sensor_samples" -> ds.queryLong("SELECT count(*) FROM sensor_samples WHERE user_id = ? AND activity_id = ?", user, id)
        "activity_stats" -> ds.queryLong("SELECT count(*) FROM activity_stats WHERE user_id = ? AND activity_id = ?", user, id)
        else -> error("unknown table")
    }

    private val ride = activity(
        straightRun(49.19, 16.60, count = 60) + straightRun(49.20, 16.62, count = 30, start = T0 + 5.minutes, segmentIndex = 1),
        heartRate(60),
        name = "Ride",
    )

    // --- PUT --------------------------------------------------------------------------------

    @Test
    fun `PUT creates, then GET returns every point and sample exactly`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val a = ride.copy(id = UUID.randomUUID())

        val created = client.putActivity(access, a.id, uploadOf(a, T0 + 1.minutes, notes = "Windy"))
        assertEquals(HttpStatusCode.Created, created.status)
        val state = created.syncBody<ActivityStateDto>()
        assertEquals(a.id, state.id)
        assertTrue(state.seq > 0)
        assertEquals(ContentHash.of(a.points, a.samples), state.contentHash)
        assertEquals(a.points.first().time, state.startTime)
        assertEquals(a.points.last().time, state.endTime)
        assertEquals("Windy", state.metadata.notes)
        assertEquals(T0 + 1.minutes, state.metadata.updatedAt)

        val got = client.getActivity(access, a.id)
        assertEquals(HttpStatusCode.OK, got.status)
        val download = got.syncBody<ActivityDownloadDto>()
        assertEquals(state.contentHash, download.contentHash)
        assertEquals(state.seq, download.seq)
        val back = SyncValidation.download(download)
        assertEquals(a, back.activity)
        assertEquals(listOf(0, 1), back.activity.segments().map { it.index })
        assertEquals("Windy", back.metadata.notes)
        assertEquals(state.contentHash, ContentHash.of(back.activity.points, back.activity.samples))
    }

    @Test
    fun `the same PUT twice is 201 then 200 with one copy of the points`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val a = ride.copy(id = UUID.randomUUID())
        val first = client.putActivity(access, a.id, uploadOf(a))
        val second = client.putActivity(access, a.id, uploadOf(a))
        assertEquals(HttpStatusCode.Created, first.status)
        assertEquals(HttpStatusCode.OK, second.status)
        // Unchanged metadata takes no new sequence number: nothing changed.
        assertEquals(first.syncBody<ActivityStateDto>(), second.syncBody<ActivityStateDto>())
        assertEquals(90, count("raw_points", user.id, a.id))
        assertEquals(60, count("sensor_samples", user.id, a.id))
        assertEquals(1, count("activity_stats", user.id, a.id))
    }

    @Test
    fun `concurrent identical PUTs store one copy and never fail`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val a = ride.copy(id = UUID.randomUUID())
        val statuses = coroutineScope {
            List(8) { async { client.putActivity(access, a.id, uploadOf(a)).status } }.awaitAll()
        }
        assertEquals(1, statuses.count { it == HttpStatusCode.Created }, statuses.toString())
        assertEquals(7, statuses.count { it == HttpStatusCode.OK }, statuses.toString())
        assertEquals(90, count("raw_points", user.id, a.id))
        assertEquals(1, count("activities", user.id, a.id))
    }

    @Test
    fun `a PUT with different points is 409 and the stored points stay`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val a = ride.copy(id = UUID.randomUUID())
        val stored = client.putActivity(access, a.id, uploadOf(a)).syncBody<ActivityStateDto>()

        val moved = a.copy(points = a.points.mapIndexed { i, p -> if (i == 10) p.copy(latitude = p.latitude + 1e-6) else p })
        val conflict = client.putActivity(access, a.id, uploadOf(moved, T0 + 1.minutes, notes = "changed"))
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        conflict.assertSyncError("content_conflict")

        val fewer = a.copy(points = a.points.take(5))
        assertEquals(HttpStatusCode.Conflict, client.putActivity(access, a.id, uploadOf(fewer)).status)

        val now = client.getActivity(access, a.id).syncBody<ActivityDownloadDto>()
        assertEquals(stored.contentHash, now.contentHash)
        assertEquals(stored.seq, now.seq)
        assertEquals("", now.metadata.notes, "a refused upload changes no metadata either")
        assertEquals(a, SyncValidation.download(now).activity)
    }

    @Test
    fun `a repeated PUT merges metadata last-write-wins`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val a = ride.copy(id = UUID.randomUUID())
        val first = client.putActivity(access, a.id, uploadOf(a, T0 + 10.minutes)).syncBody<ActivityStateDto>()

        val older = client.putActivity(access, a.id, uploadOf(a.copy(name = "Older"), T0 + 5.minutes))
        assertEquals(HttpStatusCode.OK, older.status)
        assertEquals(first, older.syncBody<ActivityStateDto>())

        val newer = client.putActivity(access, a.id, uploadOf(a.copy(name = "Newer"), T0 + 20.minutes)).syncBody<ActivityStateDto>()
        assertEquals("Newer", newer.metadata.name)
        assertTrue(newer.seq > first.seq)
    }

    @Test
    fun `PUT accepts a gzip body`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val a = ride.copy(id = UUID.randomUUID())
        val response = client.putActivity(access, a.id, uploadOf(a), gzip = true)
        assertEquals(HttpStatusCode.Created, response.status)
        assertEquals(ContentHash.of(a.points, a.samples), response.syncBody<ActivityStateDto>().contentHash)
    }

    @Test
    fun `bad encodings and bad gzip are refused`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val body = SyncJson.encodeToString(uploadOf(ride)).encodeToByteArray()
        val id = UUID.randomUUID().toString()

        val br = client.putActivityRaw(access, id, body, contentEncoding = "br")
        assertEquals(HttpStatusCode.UnsupportedMediaType, br.status)
        br.assertSyncError("unsupported_encoding")

        val notGzip = client.putActivityRaw(access, id, body, contentEncoding = "gzip")
        assertEquals(HttpStatusCode.BadRequest, notGzip.status)
        notGzip.assertSyncError("malformed_body")

        val truncated = client.putActivityRaw(access, id, gzip(body).copyOf(40), contentEncoding = "gzip")
        assertEquals(HttpStatusCode.BadRequest, truncated.status)
    }

    @Test
    fun `bodies over the limit are 413, as sent or once decompressed`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val id = UUID.randomUUID().toString()

        // A gzip bomb: a few dozen kilobytes that inflate past the limit.
        val bomb = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { gz ->
                val chunk = ByteArray(1 shl 20) { ' '.code.toByte() }
                repeat((SyncHttpLimits.MAX_UPLOAD_BYTES / chunk.size).toInt() + 1) { gz.write(chunk) }
            }
        }.toByteArray()
        assertTrue(bomb.size < 1_000_000)
        val inflated = client.putActivityRaw(access, id, bomb, contentEncoding = "gzip")
        assertEquals(HttpStatusCode.PayloadTooLarge, inflated.status)
        inflated.assertSyncError("payload_too_large")

        // Plain, one byte over: refused on its Content-Length before it is read.
        val plain = client.putActivityRaw(access, id, ByteArray(SyncHttpLimits.MAX_UPLOAD_BYTES.toInt() + 1) { ' '.code.toByte() })
        assertEquals(HttpStatusCode.PayloadTooLarge, plain.status)
        plain.assertSyncError("payload_too_large")
    }

    @Test
    fun `invalid uploads are 400 naming the field only`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val a = ride.copy(id = UUID.randomUUID())

        val badPoint = uploadOf(a).let { dto ->
            dto.copy(points = dto.points.toMutableList().also { it[1] = it[1].copy(latitude = 90.5) })
        }
        val r1 = client.putActivity(access, a.id, badPoint)
        assertEquals(HttpStatusCode.BadRequest, r1.status)
        r1.assertSyncError("invalid_field", "points[1].latitude")

        val badType = uploadOf(a).let { it.copy(metadata = it.metadata.copy(type = "UNICYCLING")) }
        client.putActivity(access, a.id, badType).assertSyncError("invalid_field", "metadata.type")

        val badSample = uploadOf(a).let { dto -> dto.copy(samples = listOf(dto.samples[0].copy(type = "GLUCOSE"))) }
        client.putActivity(access, a.id, badSample).assertSyncError("invalid_field", "samples[0].type")

        val longName = uploadOf(a.copy(name = "x".repeat(257)))
        client.putActivity(access, a.id, longName).assertSyncError("invalid_field", "metadata.name")

        val malformed = client.putActivityRaw(access, a.id.toString(), """{"metadata":{"name":"x",""".encodeToByteArray())
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        malformed.assertSyncError("malformed_body")

        val nan = client.putActivityRaw(
            access, a.id.toString(),
            """{"metadata":{"name":"x","type":"CYCLING","updatedAt":"2026-01-01T00:00:00Z"},"points":[{"time":"2026-01-01T00:00:00Z","latitude":NaN,"longitude":1}]}""".encodeToByteArray(),
        )
        nan.assertSyncError("malformed_body")

        val notUuid = client.putActivityRaw(access, "not-a-uuid", SyncJson.encodeToString(uploadOf(a)).encodeToByteArray())
        assertEquals(HttpStatusCode.BadRequest, notUuid.status)
        notUuid.assertSyncError("invalid_field", "id")

        assertNull(repo.find(user.id, a.id))
    }

    @Test
    fun `every sync route needs an access token`() = withServer {
        val id = UUID.randomUUID()
        assertEquals(HttpStatusCode.Unauthorized, client.putActivityRaw(null, id.toString(), "{}".encodeToByteArray()).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/activities/$id").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/sync/changes").status)
        assertEquals(HttpStatusCode.Unauthorized, client.getActivity("not-a-token", id).status)
    }

    // --- GET --------------------------------------------------------------------------------

    @Test
    fun `GET is 404 for an unknown id and 410 for a deleted one`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val unknown = client.getActivity(access, UUID.randomUUID())
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        unknown.assertSyncError("not_found")

        val a = ride.copy(id = UUID.randomUUID())
        client.putActivity(access, a.id, uploadOf(a))
        assertEquals(HttpStatusCode.NoContent, client.deleteActivity(access, a.id, T0 + 1.minutes).status)
        val gone = client.getActivity(access, a.id)
        assertEquals(HttpStatusCode.Gone, gone.status)
        gone.assertSyncError("gone")
    }

    // --- PATCH ------------------------------------------------------------------------------

    @Test
    fun `PATCH is last-write-wins and a tie keeps the server's value`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val a = ride.copy(id = UUID.randomUUID())
        val created = client.putActivity(access, a.id, uploadOf(a, T0 + 10.minutes)).syncBody<ActivityStateDto>()
        val base = created.metadata

        val older = client.patchActivity(access, a.id, base.copy(name = "Older", updatedAt = T0 + 9.minutes))
        assertEquals(HttpStatusCode.OK, older.status)
        assertEquals(created, older.syncBody<ActivityStateDto>())

        val tie = client.patchActivity(access, a.id, base.copy(name = "Tie", updatedAt = T0 + 10.minutes))
        assertEquals(created, tie.syncBody<ActivityStateDto>())

        val newer = client.patchActivity(
            access, a.id,
            base.copy(name = "Newer", notes = "Rain later", type = "RUNNING", updatedAt = T0 + 11.minutes),
        ).syncBody<ActivityStateDto>()
        assertEquals("Newer", newer.metadata.name)
        assertEquals("Rain later", newer.metadata.notes)
        assertEquals("RUNNING", newer.metadata.type)
        assertEquals(T0 + 11.minutes, newer.metadata.updatedAt)
        assertTrue(newer.seq > created.seq)
        assertEquals(created.contentHash, newer.contentHash)

        // The type drives the statistics, so they were recomputed.
        val summary = repo.summaries(user.id).single { it.id == a.id }
        assertEquals(ActivityType.RUNNING, summary.type)
        assertEquals(Statistics.compute(a.copy(type = ActivityType.RUNNING)), summary.stats)

        val got = client.getActivity(access, a.id).syncBody<ActivityDownloadDto>()
        assertEquals(newer.metadata, got.metadata)
        assertEquals(a.points, SyncValidation.download(got).activity.points)
    }

    @Test
    fun `PATCH is 404, 410 or 400 as it should be`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val a = ride.copy(id = UUID.randomUUID())
        val meta = uploadOf(a).metadata
        client.patchActivity(access, UUID.randomUUID(), meta).also {
            assertEquals(HttpStatusCode.NotFound, it.status)
            it.assertSyncError("not_found")
        }
        client.putActivity(access, a.id, uploadOf(a))
        client.patchActivity(access, a.id, meta.copy(visibility = "public")).assertSyncError("invalid_field", "metadata.visibility")
        client.patchActivity(access, a.id, meta.copy(notes = "n".repeat(10_001))).assertSyncError("invalid_field", "metadata.notes")
        client.deleteActivity(access, a.id)
        client.patchActivity(access, a.id, meta.copy(updatedAt = T0 + 60.minutes)).also {
            assertEquals(HttpStatusCode.Gone, it.status)
            it.assertSyncError("gone")
        }
    }

    // --- DELETE -----------------------------------------------------------------------------

    @Test
    fun `DELETE purges the raw data and a later PUT is 410`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val a = ride.copy(id = UUID.randomUUID())
        client.putActivity(access, a.id, uploadOf(a))
        assertEquals(90, count("raw_points", user.id, a.id))

        assertEquals(HttpStatusCode.NoContent, client.deleteActivity(access, a.id, T0 + 30.minutes).status)
        for (table in listOf("activities", "raw_points", "sensor_samples", "activity_stats")) {
            assertEquals(0, count(table, user.id, a.id), table)
        }
        assertEquals(T0 + 30.minutes, repo.tombstone(user.id, a.id))

        // Idempotent: the second delete keeps the first time.
        assertEquals(HttpStatusCode.NoContent, client.deleteActivity(access, a.id, T0 + 40.minutes).status)
        assertEquals(T0 + 30.minutes, repo.tombstone(user.id, a.id))

        val again = client.putActivity(access, a.id, uploadOf(a))
        assertEquals(HttpStatusCode.Gone, again.status)
        again.assertSyncError("gone")
        assertEquals(0, count("raw_points", user.id, a.id))
    }

    @Test
    fun `DELETE of an id never uploaded leaves a tombstone`() = withServer {
        val user = createTestUser()
        val access = client.loginMobile(user).access
        val id = UUID.randomUUID()
        assertEquals(HttpStatusCode.NoContent, client.deleteActivity(access, id, T0).status)
        assertEquals(T0, repo.tombstone(user.id, id))
        assertEquals(HttpStatusCode.Gone, client.putActivity(access, id, uploadOf(ride.copy(id = id))).status)
    }

    @Test
    fun `DELETE without a time uses the server clock, and a bad time is 400`() {
        val clock = MutableClock()
        withServer(testConfig(), clock) {
            val user = createTestUser()
            val access = client.loginMobile(user).access
            val bad = UUID.randomUUID()
            val r = client.rawDelete("/api/v1/activities/$bad?deletedAt=yesterday", access)
            assertEquals(HttpStatusCode.BadRequest, r.status)
            r.assertSyncError("invalid_field", "deletedAt")
            assertNull(repo.tombstone(user.id, bad))
            val early = client.rawDelete("/api/v1/activities/$bad?deletedAt=1800-01-01T00:00:00Z", access)
            early.assertSyncError("invalid_field", "deletedAt")

            val id = UUID.randomUUID()
            client.deleteActivity(access, id)
            assertEquals(ContentHash.truncateToMicros(clock.instant().toKotlinInstant()), repo.tombstone(user.id, id))
        }
    }

    private suspend fun HttpClient.rawDelete(path: String, access: String) =
        delete(path) { bearerAuth(access) }

    @Test
    fun `sub-second instants survive the round trip`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val a = ride.copy(id = UUID.randomUUID())
        val updatedAt = T0 + 1.seconds + 123.microseconds
        val state = client.putActivity(access, a.id, uploadOf(a, updatedAt)).syncBody<ActivityStateDto>()
        assertEquals(updatedAt, state.metadata.updatedAt)
    }
}
