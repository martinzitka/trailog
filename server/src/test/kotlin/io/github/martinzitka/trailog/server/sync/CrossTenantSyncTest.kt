package io.github.martinzitka.trailog.server.sync

import io.github.martinzitka.trailog.core.sync.ActivityDownloadDto
import io.github.martinzitka.trailog.core.sync.ActivityStateDto
import io.github.martinzitka.trailog.core.sync.SyncChangesDto
import io.github.martinzitka.trailog.core.sync.SyncValidation
import io.github.martinzitka.trailog.server.activities.ActivityRepository
import io.github.martinzitka.trailog.server.support.T0
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.activity
import io.github.martinzitka.trailog.server.support.changes
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.deleteActivity
import io.github.martinzitka.trailog.server.support.getActivity
import io.github.martinzitka.trailog.server.support.heartRate
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.patchActivity
import io.github.martinzitka.trailog.server.support.putActivity
import io.github.martinzitka.trailog.server.support.queryLong
import io.github.martinzitka.trailog.server.support.straightRun
import io.github.martinzitka.trailog.server.support.syncBody
import io.github.martinzitka.trailog.server.support.uploadOf
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Cross-tenant access is a data breach, not a bug (CLAUDE.md). User B attempts every sync
 * operation against user A's activity id, and each must neither reveal nor touch A's data.
 */
class CrossTenantSyncTest {
    private val ds = TestDatabase.dataSource
    private val repo = ActivityRepository(ds)

    private val alicesRide = activity(
        straightRun(49.1951234, 16.6078765, count = 40),
        heartRate(40),
        name = "Alice's ride",
    )

    /** A's activity stored, and a snapshot of everything A can see of it. */
    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.setUp(): Setup {
        val alice = createTestUser()
        val bob = createTestUser()
        val a = alicesRide.copy(id = UUID.randomUUID())
        val aliceAccess = client.loginMobile(alice).access
        val state = client.putActivity(aliceAccess, a.id, uploadOf(a, T0 + 1.minutes, notes = "secret notes"))
            .syncBody<ActivityStateDto>()
        val snapshot = client.getActivity(aliceAccess, a.id).syncBody<ActivityDownloadDto>()
        return Setup(alice.id, aliceAccess, bob.id, client.loginMobile(bob).access, a.id, state, snapshot)
    }

    private class Setup(
        val alice: UUID,
        val aliceAccess: String,
        val bob: UUID,
        val bobAccess: String,
        val id: UUID,
        val state: ActivityStateDto,
        val snapshot: ActivityDownloadDto,
    )

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.assertAliceIntact(s: Setup) {
        val now = client.getActivity(s.aliceAccess, s.id)
        assertEquals(HttpStatusCode.OK, now.status)
        assertEquals(s.snapshot, now.syncBody<ActivityDownloadDto>())
        assertNull(repo.tombstone(s.alice, s.id))
        assertEquals(40, ds.queryLong("SELECT count(*) FROM raw_points WHERE user_id = ? AND activity_id = ?", s.alice, s.id))
    }

    @Test
    fun `B cannot read A's activity`() = withServer {
        val s = setUp()
        val response = client.getActivity(s.bobAccess, s.id)
        assertEquals(HttpStatusCode.NotFound, response.status)
        val body = response.bodyAsText()
        assertFalse("secret" in body || "Alice" in body || s.state.contentHash in body, body)
        // Exactly what an id nobody holds answers.
        assertEquals(body, client.getActivity(s.bobAccess, UUID.randomUUID()).bodyAsText())
    }

    @Test
    fun `B cannot edit A's metadata`() = withServer {
        val s = setUp()
        val takeover = s.state.metadata.copy(name = "Bob was here", updatedAt = T0 + 600.minutes)
        val response = client.patchActivity(s.bobAccess, s.id, takeover)
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertFalse("Alice" in response.bodyAsText())
        assertAliceIntact(s)
    }

    @Test
    fun `B's delete of A's id tombstones only in B's tenant`() = withServer {
        val s = setUp()
        assertEquals(HttpStatusCode.NoContent, client.deleteActivity(s.bobAccess, s.id, T0 + 5.minutes).status)
        assertEquals(T0 + 5.minutes, repo.tombstone(s.bob, s.id))
        assertAliceIntact(s)

        // A's feed shows no tombstone; B's shows B's own.
        val alices = client.changes(s.aliceAccess).syncBody<SyncChangesDto>().entries
        assertEquals(listOf(false), alices.map { it.deleted })
        val bobs = client.changes(s.bobAccess).syncBody<SyncChangesDto>().entries
        assertEquals(listOf(true), bobs.map { it.deleted })
    }

    @Test
    fun `B's PUT with A's id creates B's own copy and leaves A's untouched`() = withServer {
        val s = setUp()
        val bobs = activity(straightRun(50.0812345, 14.4212345, count = 7), name = "Bob's walk", id = s.id)
        val created = client.putActivity(s.bobAccess, s.id, uploadOf(bobs, T0 + 2.minutes))
        assertEquals(HttpStatusCode.Created, created.status, "not a conflict: B holds no such activity")
        assertAliceIntact(s)

        val bobsCopy = client.getActivity(s.bobAccess, s.id).syncBody<ActivityDownloadDto>()
        assertEquals(bobs, SyncValidation.download(bobsCopy).activity)

        // Even a byte-identical upload of A's ride is B's own copy, not a match against A's.
        val other = UUID.randomUUID()
        val bobAgain = client.putActivity(s.bobAccess, other, uploadOf(alicesRide.copy(id = other)))
        assertEquals(HttpStatusCode.Created, bobAgain.status)
        assertAliceIntact(s)
    }

    @Test
    fun `B's changes feed never contains A's entries`() = withServer {
        val s = setUp()
        val aliceDeleted = UUID.randomUUID()
        client.deleteActivity(s.aliceAccess, aliceDeleted, T0)
        client.patchActivity(s.aliceAccess, s.id, s.state.metadata.copy(name = "edited", updatedAt = T0 + 9.minutes))

        val bobsOwn = activity(straightRun(50.08, 14.42, count = 3), id = UUID.randomUUID())
        client.putActivity(s.bobAccess, bobsOwn.id, uploadOf(bobsOwn))

        val feed = client.changes(s.bobAccess, since = "0", limit = 500)
        val text = feed.bodyAsText()
        val entries = feed.syncBody<SyncChangesDto>().entries
        assertEquals(listOf(bobsOwn.id), entries.map { it.id })
        assertFalse(s.id.toString() in text)
        assertFalse(aliceDeleted.toString() in text)

        // And the other way round.
        val alices = client.changes(s.aliceAccess).syncBody<SyncChangesDto>().entries.map { it.id }
        assertTrue(bobsOwn.id !in alices)
        assertEquals(setOf(s.id, aliceDeleted), alices.toSet())
    }
}
