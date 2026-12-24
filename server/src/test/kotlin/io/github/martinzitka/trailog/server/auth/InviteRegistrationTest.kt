package io.github.martinzitka.trailog.server.auth

import io.github.martinzitka.trailog.server.support.MutableClock
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.json
import io.github.martinzitka.trailog.server.support.jsonBody
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.me
import io.github.martinzitka.trailog.server.support.postJson
import io.github.martinzitka.trailog.server.support.randomPassword
import io.github.martinzitka.trailog.server.support.refreshCookieValue
import io.github.martinzitka.trailog.server.support.str
import io.github.martinzitka.trailog.server.support.testUsers
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class InviteRegistrationTest {

    private suspend fun HttpClient.createInvite(adminAccess: String): HttpResponse =
        postJson("/api/v1/invites", "", bearer = adminAccess)

    private suspend fun HttpClient.register(
        code: String,
        username: String = "new-" + UUID.randomUUID().toString().take(8),
        password: String = randomPassword(),
        clientType: String = "mobile",
    ): HttpResponse = postJson(
        "/api/v1/auth/register",
        json("inviteCode" to code, "username" to username, "password" to password, "clientType" to clientType),
    )

    @Test
    fun `an admin issues an invite, the code is shown once and only its hash stored`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        val response = client.createInvite(admin.access)
        assertEquals(HttpStatusCode.Created, response.status)
        val body = response.jsonBody()
        assertEquals(setOf("id", "code", "expiresAt"), body.keys)
        val code = body.str("code")
        assertEquals(22, code.length) // 128 bits, base64url, no padding
        val expires = Instant.parse(body.str("expiresAt"))
        assertTrue(Duration.between(Instant.now(), expires) > Duration.ofDays(6))

        val list = client.get("/api/v1/invites") { bearerAuth(admin.access) }
        assertEquals(HttpStatusCode.OK, list.status)
        val text = list.bodyAsText()
        assertTrue(body.str("id") in text)
        assertFalse(code in text)
    }

    @Test
    fun `an invite registers one account, which can then sign in`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        val code = client.createInvite(admin.access).jsonBody().str("code")
        val username = "new-" + UUID.randomUUID().toString().take(8)
        val password = randomPassword()

        val registered = client.register(code, username, password)
        assertEquals(HttpStatusCode.Created, registered.status)
        val tokens = registered.jsonBody()
        val me = client.me(tokens.str("accessToken")).jsonBody()
        assertEquals(username, me.str("username"))
        assertEquals("user", me.str("role"))

        val again = client.register(code)
        assertEquals(HttpStatusCode.BadRequest, again.status)
        assertEquals("""{"error":"invalid_invite"}""", again.jsonBody().toString())

        val login = client.postJson(
            "/api/v1/auth/login",
            json("username" to username, "password" to password, "clientType" to "mobile"),
        )
        assertEquals(HttpStatusCode.OK, login.status)
    }

    @Test
    fun `web registration sets the refresh cookie`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        val code = client.createInvite(admin.access).jsonBody().str("code")
        val registered = client.register(code, clientType = "web")
        assertEquals(HttpStatusCode.Created, registered.status)
        assertNotNull(registered.refreshCookieValue())
        assertEquals(setOf("accessToken", "expiresIn"), registered.jsonBody().keys)
    }

    @Test
    fun `unknown, expired and deleted codes are refused alike`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val admin = client.loginMobile(createTestUser(Role.ADMIN))
            assertEquals("""{"error":"invalid_invite"}""", client.register(Secrets.token(16)).jsonBody().toString())

            val expiring = client.createInvite(admin.access).jsonBody().str("code")
            val deleted = client.createInvite(admin.access).jsonBody()
            assertEquals(
                HttpStatusCode.NoContent,
                client.delete("/api/v1/invites/${deleted.str("id")}") { bearerAuth(admin.access) }.status,
            )
            assertEquals(HttpStatusCode.BadRequest, client.register(deleted.str("code")).status)

            clock.advance(AuthLimits.INVITE.plusSeconds(1))
            val expired = client.register(expiring)
            assertEquals(HttpStatusCode.BadRequest, expired.status)
            assertEquals("""{"error":"invalid_invite"}""", expired.jsonBody().toString())
        }
    }

    @Test
    fun `a taken username or a weak password leaves the invite unused`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        val code = client.createInvite(admin.access).jsonBody().str("code")
        val existing = createTestUser()

        val taken = client.register(code, username = existing.username.uppercase())
        assertEquals(HttpStatusCode.Conflict, taken.status)
        assertEquals("""{"error":"username_taken"}""", taken.jsonBody().toString())

        val weak = client.register(code, password = "short")
        assertEquals(HttpStatusCode.BadRequest, weak.status)
        assertEquals("""{"error":"password_too_short"}""", weak.jsonBody().toString())

        val badName = client.register(code, username = "has space")
        assertEquals("""{"error":"invalid_username"}""", badName.jsonBody().toString())

        assertEquals(HttpStatusCode.Created, client.register(code).status)
    }

    @Test
    fun `an invalid code does not reveal whether a username exists`() = withServer {
        val existing = createTestUser()
        val r = client.register(Secrets.token(16), username = existing.username)
        assertEquals("""{"error":"invalid_invite"}""", r.jsonBody().toString())
    }

    @Test
    fun `two concurrent registrations with one code, exactly one succeeds`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        repeat(3) {
            val code = client.createInvite(admin.access).jsonBody().str("code")
            val names = List(2) { "race-" + UUID.randomUUID().toString().take(8) }
            val statuses = coroutineScope {
                names.map { name -> async { client.register(code, username = name).status } }.awaitAll()
            }
            assertEquals(
                listOf(HttpStatusCode.Created, HttpStatusCode.BadRequest),
                statuses.sortedBy { it.value },
                "$statuses",
            )
            assertEquals(1, names.count { testUsers.findByUsername(it) != null })
        }
    }

    @Test
    fun `deleting an unknown invite is 404`() = withServer {
        val admin = client.loginMobile(createTestUser(Role.ADMIN))
        assertEquals(
            HttpStatusCode.NotFound,
            client.delete("/api/v1/invites/${UUID.randomUUID()}") { bearerAuth(admin.access) }.status,
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.delete("/api/v1/invites/nope") { bearerAuth(admin.access) }.status,
        )
    }

    @Test
    fun `redemption is single-use under real thread concurrency`() {
        val ds = TestDatabase.dataSource
        val users = UserRepository(ds)
        val invites = InviteRepository(ds)
        val auth = PasswordAuth(
            ds, users, invites, SessionStore(ds), LoginThrottle(ds), PasswordHasher(), Clock.systemUTC(),
        )
        val admin = createTestUser(Role.ADMIN)
        repeat(3) {
            val code = invites.create(admin.id, Instant.now()).code
            val barrier = CyclicBarrier(4)
            val results = runBlocking {
                (1..4).map { i ->
                    async(Dispatchers.IO) {
                        barrier.await()
                        auth.register(code, "thread-$i-" + UUID.randomUUID().toString().take(8), randomPassword())
                    }
                }.awaitAll()
            }
            assertEquals(1, results.count { it is RegisterResult.Registered }, "$results")
            assertEquals(3, results.count { it == RegisterResult.InvalidInvite }, "$results")
        }
    }
}
