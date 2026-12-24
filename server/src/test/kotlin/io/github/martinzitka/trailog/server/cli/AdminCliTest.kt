package io.github.martinzitka.trailog.server.cli

import io.github.martinzitka.trailog.server.auth.PasswordHasher
import io.github.martinzitka.trailog.server.auth.Role
import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.auth.UserRepository
import io.github.martinzitka.trailog.server.support.TestDatabase
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminCliTest {
    private val db = TestDatabase.dataSource
    private val users = UserRepository(db)
    private val now = Instant.parse("2026-12-24T10:00:00Z")

    // Built at run time so no password literal sits in the fixtures.
    private val password = "pw-" + UUID.randomUUID()

    private val stdout = ByteArrayOutputStream()
    private val stderr = ByteArrayOutputStream()
    private val output get() = stdout.toString(Charsets.UTF_8) + stderr.toString(Charsets.UTF_8)

    private fun cli(stdin: String = "$password\n") = AdminCli(
        dataSource = db,
        password = PasswordInput.firstLine(stdin.reader().buffered()),
        out = PrintStream(stdout, true, Charsets.UTF_8),
        err = PrintStream(stderr, true, Charsets.UTF_8),
        clock = Clock.fixed(now, ZoneOffset.UTC),
    )

    private fun name() = "cli-${UUID.randomUUID().toString().take(8)}"

    private fun assertNoPassword() = assertFalse(password in output, "the password reached the output")

    @Test
    fun `create-user stores a verifiable Argon2id hash and the requested role`() {
        val n = name()
        assertEquals(0, cli().run(Command.CreateUser(n, admin = true, displayName = "Admin")))
        val user = assertNotNull(users.findByUsername(n))
        assertEquals(Role.ADMIN, user.role)
        assertEquals("Admin", user.displayName)
        assertTrue(user.passwordHash!!.startsWith("\$argon2id\$"))
        assertTrue(PasswordHasher().verify(password, user.passwordHash!!))
        assertTrue("Created admin '$n'" in stdout.toString())
        assertNoPassword()
    }

    @Test
    fun `create-user makes a plain user by default`() {
        val n = name()
        assertEquals(0, cli().run(Command.CreateUser(n)))
        assertEquals(Role.USER, users.findByUsername(n)!!.role)
    }

    @Test
    fun `create-user --no-password reads nothing and stores no hash`() {
        val n = name()
        assertEquals(0, cli(stdin = "").run(Command.CreateUser(n, noPassword = true)))
        val user = assertNotNull(users.findByUsername(n))
        assertNull(user.passwordHash)
        assertTrue("identity provider" in stdout.toString())
    }

    @Test
    fun `a password breaking the policy is refused and nothing is created`() {
        val n = name()
        val short = "short-pw"
        assertEquals(1, cli(stdin = "$short\n").run(Command.CreateUser(n)))
        assertNull(users.findByUsername(n))
        assertTrue("too short" in stderr.toString())
        assertFalse(short in output)
    }

    @Test
    fun `no password on stdin is an error`() {
        val n = name()
        assertEquals(1, cli(stdin = "").run(Command.CreateUser(n)))
        assertNull(users.findByUsername(n))
        assertTrue("no password on stdin" in stderr.toString())
    }

    @Test
    fun `a taken username is refused whatever its case`() {
        val n = name()
        assertEquals(0, cli().run(Command.CreateUser(n)))
        assertEquals(1, cli().run(Command.CreateUser(n.uppercase())))
        assertTrue("already taken" in stderr.toString())
        assertNoPassword()
    }

    @Test
    fun `an invalid username is refused`() {
        assertEquals(1, cli().run(Command.CreateUser("has space")))
        assertTrue("invalid username" in stderr.toString())
    }

    @Test
    fun `set-password replaces the hash and revokes every live session`() {
        val user = users.create(name(), PasswordHasher().hash("old-" + UUID.randomUUID()))
        val live = insertSession(user.id)
        val alreadyRevoked = insertSession(user.id, revokedReason = "logout")
        val other = users.create(name(), null)
        val othersSession = insertSession(other.id)

        assertEquals(0, cli().run(Command.SetPassword(user.username)))

        assertTrue(PasswordHasher().verify(password, users.findById(user.id)!!.passwordHash!!))
        assertEquals(now to "password_changed", revocation(live))
        assertEquals("logout", revocation(alreadyRevoked)!!.second)
        assertNull(revocation(othersSession), "another user's session was touched")
        assertTrue("Signed out of 1 session." in stdout.toString())
        assertNoPassword()
    }

    @Test
    fun `set-password for an unknown user fails`() {
        assertEquals(1, cli().run(Command.SetPassword(name())))
        assertTrue("no user named" in stderr.toString())
    }

    @Test
    fun `create-invite prints a code whose hash, and only whose hash, is stored`() {
        assertEquals(0, cli().run(Command.CreateInvite(days = 3)))
        val code = stdout.toString().trim().lines().last()
        assertEquals(22, code.length) // 128 bits, base64url without padding
        db.connection.use { c ->
            c.prepareStatement("SELECT code_hash, created_by, expires_at FROM invites WHERE code_hash = ?").use { st ->
                st.setBytes(1, Secrets.sha256(code))
                st.executeQuery().use { rs ->
                    assertTrue(rs.next(), "no invite row for the printed code")
                    assertContentEquals(Secrets.sha256(code), rs.getBytes("code_hash"))
                    assertNull(rs.getObject("created_by"))
                    assertEquals(now.plus(Duration.ofDays(3)), rs.getTimestamp("expires_at").toInstant())
                }
            }
            // The code itself appears nowhere in the table.
            c.prepareStatement("SELECT count(*) FROM invites WHERE position(? in (invites.*)::text) > 0").use { st ->
                st.setString(1, code)
                st.executeQuery().use { rs ->
                    rs.next()
                    assertEquals(0, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun `disable-user disables and revokes sessions, enable-user restores sign-in`() {
        val user = users.create(name(), null)
        val session = insertSession(user.id)

        assertEquals(0, cli().run(Command.DisableUser(user.username)))
        assertTrue(users.findById(user.id)!!.disabled)
        assertEquals(now to "disabled", revocation(session))

        assertEquals(0, cli().run(Command.DisableUser(user.username)))
        assertTrue("already disabled" in stdout.toString())

        assertEquals(0, cli().run(Command.EnableUser(user.username)))
        assertFalse(users.findById(user.id)!!.disabled)
        assertEquals(0, cli().run(Command.EnableUser(user.username)))
        assertTrue("not disabled" in stdout.toString())
    }

    @Test
    fun `an interactive mismatch is refused and both answers are wiped`() {
        val answers = mutableListOf("first-" + UUID.randomUUID(), "second-" + UUID.randomUUID())
        val given = mutableListOf<CharArray>()
        val input = PasswordInput.interactive { answers.removeFirst().toCharArray().also(given::add) }
        val e = assertFailsWith<CliException> { input.read() }
        assertEquals("the passwords do not match", e.message)
        assertTrue(given.all { chars -> chars.all { it == '\u0000' } })
    }

    @Test
    fun `an interactive match returns the password`() {
        val input = PasswordInput.interactive { password.toCharArray() }
        assertEquals(password, input.read())
    }

    @Test
    fun `link-identity links a provider subject to an existing user, once`() {
        val n = name()
        assertEquals(0, cli().run(Command.CreateUser(n, noPassword = true)))
        val user = assertNotNull(users.findByUsername(n))
        val issuer = "https://auth.example/application/o/trailog/"
        val subject = "sub-" + UUID.randomUUID()

        assertEquals(0, cli().run(Command.LinkIdentity(n, issuer, subject)))
        assertEquals(
            user.id,
            db.connection.use { c ->
                c.prepareStatement("SELECT user_id FROM user_identities WHERE issuer = ? AND subject = ?").use { st ->
                    st.setString(1, issuer)
                    st.setString(2, subject)
                    st.executeQuery().use { rs -> rs.next(); rs.getObject(1, UUID::class.java) }
                }
            },
        )
        // Linking it again to the same user is harmless; to someone else, refused.
        assertEquals(0, cli().run(Command.LinkIdentity(n, issuer, subject)))
        val other = name()
        assertEquals(0, cli().run(Command.CreateUser(other, noPassword = true)))
        assertEquals(1, cli().run(Command.LinkIdentity(other, issuer, subject)))
        assertTrue("already linked to '$n'" in stderr.toString(), output)
    }

    @Test
    fun `link-identity checks its arguments`() {
        val n = name()
        assertEquals(0, cli().run(Command.CreateUser(n, noPassword = true)))
        assertEquals(1, cli().run(Command.LinkIdentity(n, "http://auth.example/", "s")))
        assertEquals(1, cli().run(Command.LinkIdentity(n, "https://auth.example/", " ")))
        assertEquals(1, cli().run(Command.LinkIdentity(n, "https://auth.example/", "s".repeat(256))))
        assertEquals(1, cli().run(Command.LinkIdentity(name(), "https://auth.example/", "s")))
    }

    @Test
    fun `serve and help are not admin commands`() {
        assertFailsWith<IllegalArgumentException> { cli().run(Command.Serve) }
    }

    private fun insertSession(userId: UUID, revokedReason: String? = null): UUID {
        val id = UUID.randomUUID()
        db.connection.use { c ->
            c.prepareStatement(
                """
                INSERT INTO auth_sessions (id, user_id, client_type, method, expires_at, revoked_at, revoke_reason)
                VALUES (?, ?, 'mobile', 'password', now() + interval '90 days', ?, ?)
                """.trimIndent(),
            ).use { st ->
                st.setObject(1, id)
                st.setObject(2, userId)
                st.setTimestamp(3, revokedReason?.let { Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")) })
                st.setString(4, revokedReason)
                st.executeUpdate()
            }
        }
        return id
    }

    /** (revoked_at, revoke_reason), or null while the session is live. */
    private fun revocation(sessionId: UUID): Pair<Instant, String>? =
        db.connection.use { c ->
            c.prepareStatement("SELECT revoked_at, revoke_reason FROM auth_sessions WHERE id = ?").use { st ->
                st.setObject(1, sessionId)
                st.executeQuery().use { rs ->
                    rs.next()
                    rs.getTimestamp("revoked_at")?.let { it.toInstant() to rs.getString("revoke_reason") }
                }
            }
        }
}
