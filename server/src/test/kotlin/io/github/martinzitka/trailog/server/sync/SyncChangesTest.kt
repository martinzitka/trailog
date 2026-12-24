package io.github.martinzitka.trailog.server.sync

import io.github.martinzitka.trailog.core.sync.ActivityStateDto
import io.github.martinzitka.trailog.core.sync.ContentHash
import io.github.martinzitka.trailog.core.sync.SyncChangeDto
import io.github.martinzitka.trailog.core.sync.SyncChangesDto
import io.github.martinzitka.trailog.server.support.T0
import io.github.martinzitka.trailog.server.support.activity
import io.github.martinzitka.trailog.server.support.assertSyncError
import io.github.martinzitka.trailog.server.support.changes
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.deleteActivity
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.patchActivity
import io.github.martinzitka.trailog.server.support.putActivity
import io.github.martinzitka.trailog.server.support.straightRun
import io.github.martinzitka.trailog.server.support.syncBody
import io.github.martinzitka.trailog.server.support.uploadOf
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** `GET /api/v1/sync/changes`: the feed a device pulls to learn what changed elsewhere. */
class SyncChangesTest {

    private suspend fun HttpClient.readAll(access: String, since: String = "0", limit: Int = 2): Pair<List<SyncChangeDto>, String> {
        val entries = mutableListOf<SyncChangeDto>()
        var cursor = since
        var pages = 0
        while (true) {
            val response = changes(access, cursor, limit)
            assertEquals(HttpStatusCode.OK, response.status)
            val page = response.syncBody<SyncChangesDto>()
            assertTrue(page.entries.size <= limit)
            entries += page.entries
            cursor = page.nextCursor
            if (!page.hasMore) break
            assertTrue(++pages < 100, "runaway pagination")
        }
        return entries to cursor
    }

    @Test
    fun `an empty feed has nothing and keeps the cursor`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val page = client.changes(access).syncBody<SyncChangesDto>()
        assertEquals(SyncChangesDto(emptyList(), "0", false), page)
    }

    @Test
    fun `pages come in seq order and the cursor only moves forward`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val uploaded = List(5) { i ->
            val a = activity(straightRun(49.19, 16.60, count = 5, start = T0 + (i * 10).minutes), id = UUID.randomUUID())
            client.putActivity(access, a.id, uploadOf(a)).syncBody<ActivityStateDto>()
        }

        val first = client.changes(access, limit = 2).syncBody<SyncChangesDto>()
        assertEquals(2, first.entries.size)
        assertTrue(first.hasMore)
        val (all, cursor) = client.readAll(access)
        assertEquals(uploaded.map { it.id }, all.map { it.id })
        assertEquals(all.map { it.seq }.sorted(), all.map { it.seq })
        assertEquals(all.size, all.map { it.seq }.toSet().size)
        assertEquals(all.last().seq.toString(), cursor)

        val head = all.first()
        assertFalse(head.deleted)
        assertNull(head.deletedAt)
        assertEquals(uploaded.first().metadata, head.metadata)
        assertEquals(uploaded.first().contentHash, head.contentHash)
        assertEquals(uploaded.first().startTime, head.startTime)
        assertEquals(uploaded.first().endTime, head.endTime)

        // Nothing new: an empty page that hands the same cursor back.
        val caughtUp = client.changes(access, cursor).syncBody<SyncChangesDto>()
        assertEquals(SyncChangesDto(emptyList(), cursor, false), caughtUp)

        // Resuming from the middle gives exactly the rest.
        val (rest, _) = client.readAll(access, since = first.nextCursor)
        assertEquals(all.drop(2), rest)
    }

    @Test
    fun `metadata edits and deletes bump seq, losing edits and retries do not`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        val a = activity(straightRun(49.19, 16.60, count = 5), id = UUID.randomUUID())
        val b = activity(straightRun(49.19, 16.60, count = 5), id = UUID.randomUUID())
        val stateA = client.putActivity(access, a.id, uploadOf(a, T0 + 10.minutes)).syncBody<ActivityStateDto>()
        client.putActivity(access, b.id, uploadOf(b, T0 + 10.minutes))
        val (_, cursor) = client.readAll(access)

        // A retried upload and an older edit change nothing, so the feed stays empty.
        client.putActivity(access, a.id, uploadOf(a, T0 + 10.minutes))
        client.patchActivity(access, a.id, stateA.metadata.copy(name = "stale", updatedAt = T0 + 5.minutes))
        assertEquals(emptyList(), client.changes(access, cursor).syncBody<SyncChangesDto>().entries)

        client.patchActivity(access, a.id, stateA.metadata.copy(name = "renamed", updatedAt = T0 + 20.minutes))
        client.deleteActivity(access, b.id, T0 + 30.minutes)
        val gone = UUID.randomUUID()
        client.deleteActivity(access, gone, T0 + 31.minutes)

        val (after, cursor2) = client.readAll(access, since = cursor)
        assertEquals(listOf(a.id, b.id, gone), after.map { it.id })
        assertTrue(after.first().seq > cursor.toLong())
        assertEquals("renamed", after[0].metadata!!.name)
        assertEquals(stateA.contentHash, after[0].contentHash)
        for (tombstone in after.drop(1)) {
            assertTrue(tombstone.deleted)
            assertNull(tombstone.metadata)
            assertNull(tombstone.contentHash)
            assertNull(tombstone.startTime)
        }
        assertEquals(T0 + 30.minutes, after[1].deletedAt)

        // A second delete is no change either.
        client.deleteActivity(access, b.id, T0 + 40.minutes)
        assertEquals(emptyList(), client.changes(access, cursor2).syncBody<SyncChangesDto>().entries)

        // From the start, a deleted activity appears once, as its tombstone.
        val (everything, _) = client.readAll(access)
        assertEquals(listOf(a.id, b.id, gone), everything.map { it.id })
        assertEquals(ContentHash.of(a.points, a.samples), everything[0].contentHash)
    }

    @Test
    fun `garbage cursors and limits are 400`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        for (bad in listOf("abc", "-1", "01", "1.5", "", "99999999999999999999", "9223372036854775808")) {
            val response = client.changes(access, since = bad)
            assertEquals(HttpStatusCode.BadRequest, response.status, bad)
            response.assertSyncError("invalid_cursor", "since")
        }
        assertEquals(HttpStatusCode.OK, client.changes(access, since = Long.MAX_VALUE.toString()).status)
        for (bad in listOf(0, -5)) {
            client.changes(access, limit = bad).assertSyncError("invalid_field", "limit")
        }
        // An oversized limit is clamped, not refused.
        assertEquals(HttpStatusCode.OK, client.changes(access, limit = 100_000).status)
    }

    @Test
    fun `the page size is clamped to the maximum`() = withServer {
        val access = client.loginMobile(createTestUser()).access
        repeat(SyncHttpLimits.MAX_CHANGES_PAGE + 1) { client.deleteActivity(access, UUID.randomUUID(), T0) }
        val page = client.changes(access, limit = 100_000).syncBody<SyncChangesDto>()
        assertEquals(SyncHttpLimits.MAX_CHANGES_PAGE, page.entries.size)
        assertTrue(page.hasMore)
        val rest = client.changes(access, page.nextCursor).syncBody<SyncChangesDto>()
        assertEquals(1, rest.entries.size)
        assertFalse(rest.hasMore)
    }
}
