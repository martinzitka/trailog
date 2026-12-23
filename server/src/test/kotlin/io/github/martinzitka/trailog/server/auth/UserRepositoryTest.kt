package io.github.martinzitka.trailog.server.auth

import io.github.martinzitka.trailog.server.support.TestDatabase
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserRepositoryTest {
    private val users = UserRepository(TestDatabase.dataSource)

    private fun name() = "rider-${UUID.randomUUID().toString().take(8)}"

    @Test
    fun `create and find, case-insensitively`() {
        val n = name()
        val created = users.create(n, passwordHash = null, role = Role.ADMIN)
        assertEquals(created, users.findByUsername(n.uppercase()))
        assertEquals(created, users.findById(created.id))
        assertNull(users.findByUsername("nobody-${UUID.randomUUID()}"))
    }

    @Test
    fun `a taken username is refused whatever its case`() {
        val n = name()
        users.create(n, null)
        assertFailsWith<UsernameTakenException> { users.create(n.uppercase(), null) }
    }

    @Test
    fun `usernames are validated`() {
        assertFailsWith<IllegalArgumentException> { users.create("has space", null) }
        assertFailsWith<IllegalArgumentException> { users.create("", null) }
        assertFalse(UserRepository.isValidUsername("x".repeat(65)))
    }

    @Test
    fun `password and disabled flag can be changed`() {
        val u = users.create(name(), null)
        assertTrue(users.setPassword(u.id, "\$argon2id\$x", Instant.now()))
        assertEquals("\$argon2id\$x", users.findById(u.id)!!.passwordHash)
        users.setDisabled(u.id, true, Instant.now())
        assertTrue(users.findById(u.id)!!.disabled)
    }

    @Test
    fun `toString leaks neither username nor hash`() {
        val u = users.create(name(), "\$argon2id\$secret")
        assertFalse(u.username in u.toString())
        assertFalse("secret" in u.toString())
    }
}
