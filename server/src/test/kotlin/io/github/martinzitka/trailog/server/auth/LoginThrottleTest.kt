package io.github.martinzitka.trailog.server.auth

import io.github.martinzitka.trailog.server.support.TestDatabase
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LoginThrottleTest {
    private val throttle = LoginThrottle(TestDatabase.dataSource)
    private val now = Instant.parse("2026-06-01T10:00:00Z")

    @Test
    fun `backoff starts after five failures, doubles, and caps at an hour`() {
        assertNull(LoginThrottle.lockDuration(4))
        assertEquals(60, LoginThrottle.lockDuration(5))
        assertEquals(120, LoginThrottle.lockDuration(6))
        assertEquals(3600, LoginThrottle.lockDuration(12))
        assertEquals(3600, LoginThrottle.lockDuration(10_000))
    }

    @Test
    fun `a username locks after repeated failures and unlocks on success`() {
        val name = "user-${UUID.randomUUID()}"
        repeat(4) { throttle.recordFailure(name, now) }
        assertNull(throttle.lockedUntil(name, now))
        throttle.recordFailure(name, now)
        assertEquals(now.plusSeconds(60), throttle.lockedUntil(name.uppercase(), now))
        assertNull(throttle.lockedUntil(name, now.plusSeconds(61)))
        throttle.recordSuccess(name)
        throttle.recordFailure(name, now)
        assertNull(throttle.lockedUntil(name, now))
    }

    @Test
    fun `usernames are throttled independently`() {
        val a = "a-${UUID.randomUUID()}"
        repeat(5) { throttle.recordFailure(a, now) }
        assertNotNull(throttle.lockedUntil(a, now))
        assertNull(throttle.lockedUntil("b-${UUID.randomUUID()}", now))
    }
}
