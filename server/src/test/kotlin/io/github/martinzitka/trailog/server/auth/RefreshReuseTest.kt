package io.github.martinzitka.trailog.server.auth

import com.auth0.jwt.JWT
import io.github.martinzitka.trailog.server.support.MutableClock
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.me
import io.github.martinzitka.trailog.server.support.refreshMobile
import io.github.martinzitka.trailog.server.support.rotate
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** ADR 0029: rotation, reuse detection, and the grace window. */
class RefreshReuseTest {

    private fun revokeReason(sessionId: String): String? =
        TestDatabase.dataSource.connection.use { c ->
            c.prepareStatement("SELECT revoke_reason FROM auth_sessions WHERE id = ?").use { st ->
                st.setObject(1, UUID.fromString(sessionId))
                st.executeQuery().use { rs -> rs.next(); rs.getString(1) }
            }
        }

    private fun sid(access: String) = JWT.decode(access).getClaim("sid").asString()

    @Test
    fun `reusing a rotated refresh token revokes the whole session family`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val login = client.loginMobile(createTestUser())
            clock.advance(Duration.ofMinutes(1))
            val second = client.rotate(login.refresh)
            clock.advance(Duration.ofMinutes(1))
            val third = client.rotate(second.refresh)
            assertEquals(HttpStatusCode.OK, client.me(third.access).status)

            // token1 again, long outside the grace window: theft is assumed.
            clock.advance(Duration.ofMinutes(1))
            val replay = client.refreshMobile(login.refresh)
            assertEquals(HttpStatusCode.Unauthorized, replay.status)
            assertEquals("""{"error":"invalid_token"}""", replay.bodyAsText())

            // Every token of the family is dead, and so is every access token naming the session.
            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(third.refresh).status)
            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(second.refresh).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(third.access).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(second.access).status)
            assertEquals("reuse", revokeReason(sid(third.access)))
        }
    }

    @Test
    fun `reuse of one session leaves the user's other sessions alone`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val user = createTestUser()
            val victim = client.loginMobile(user)
            val other = client.loginMobile(user)
            client.rotate(victim.refresh)
            clock.advance(Duration.ofMinutes(5))
            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(victim.refresh).status)
            assertEquals(HttpStatusCode.OK, client.me(other.access).status)
            assertEquals(HttpStatusCode.OK, client.refreshMobile(other.refresh).status)
        }
    }

    @Test
    fun `within the grace window a lost response is forgiven once`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val login = client.loginMobile(createTestUser())
            val lost = client.rotate(login.refresh) // the client never saw this response
            clock.advance(Duration.ofSeconds(5))

            val retry = client.rotate(login.refresh)
            assertNotEquals(lost.refresh, retry.refresh)
            assertEquals(HttpStatusCode.OK, client.me(retry.access).status)
            // The discarded replacement is gone; the new one carries on.
            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(lost.refresh).status)
        }
    }

    @Test
    fun `the grace window forgives only while the replacement is unused`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val login = client.loginMobile(createTestUser())
            val second = client.rotate(login.refresh)
            clock.advance(Duration.ofSeconds(2))
            val third = client.rotate(second.refresh) // the replacement was used: the response arrived
            clock.advance(Duration.ofSeconds(2))

            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(login.refresh).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(third.access).status)
            assertEquals("reuse", revokeReason(sid(third.access)))
        }
    }

    @Test
    fun `within the grace window a different user agent is treated as theft`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val login = client.loginMobile(createTestUser())
            val second = client.rotate(login.refresh)
            clock.advance(Duration.ofSeconds(3))

            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(login.refresh, ua = "Thief/1.0").status)
            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(second.refresh).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(second.access).status)
            assertEquals("reuse", revokeReason(sid(second.access)))
        }
    }

    @Test
    fun `after the grace window even a matching user agent is treated as theft`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val login = client.loginMobile(createTestUser())
            val second = client.rotate(login.refresh)
            clock.advance(AuthLimits.REUSE_GRACE.plusSeconds(1))

            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(login.refresh).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(second.access).status)
        }
    }

    @Test
    fun `concurrent refreshes with one token never yield two live tokens outside the grace rules`() {
        // At the store level, with real threads, so the row lock is what is being tested.
        val clock = MutableClock()
        val store = SessionStore(TestDatabase.dataSource)
        val user = createTestUser()
        repeat(5) {
            val session = store.create(user.id, ClientType.MOBILE, "UA", clock.instant())
            // Past the grace window for the second contender: only one may succeed.
            val barrier = CyclicBarrier(2)
            val results = runBlocking {
                (1..2).map {
                    async(Dispatchers.IO) {
                        barrier.await()
                        store.rotate(session.refreshToken.value, ClientType.MOBILE, "Other UA $it", clock.instant())
                    }
                }.awaitAll()
            }
            val rotated = results.filterIsInstance<RotationResult.Rotated>()
            assertEquals(1, rotated.size, "results: $results")
            // The loser was judged reuse (different user agent), which revokes the family.
            assertTrue(results.any { it == RotationResult.Reused })
            assertEquals(null, store.live(session.sessionId, user.id, clock.instant()))
        }
    }

    @Test
    fun `concurrent refreshes from the same client leave exactly one usable token`() {
        val clock = MutableClock()
        val store = SessionStore(TestDatabase.dataSource)
        val user = createTestUser()
        val session = store.create(user.id, ClientType.MOBILE, "UA", clock.instant())
        val barrier = CyclicBarrier(2)
        val results = runBlocking {
            (1..2).map {
                async(Dispatchers.IO) {
                    barrier.await()
                    store.rotate(session.refreshToken.value, ClientType.MOBILE, "UA", clock.instant())
                }
            }.awaitAll()
        }
        // Both succeed under the grace rule, but the first replacement was discarded: only the
        // last token issued still works.
        val tokens = results.map { (it as RotationResult.Rotated).refreshToken.value }
        val usable = tokens.filter {
            store.rotate(it, ClientType.MOBILE, "UA", clock.instant()) is RotationResult.Rotated
        }
        assertEquals(1, usable.size)
    }
}
