package io.github.martinzitka.trailog.server.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.github.martinzitka.trailog.server.support.MutableClock
import io.github.martinzitka.trailog.server.support.TEST_PUBLIC_URL
import io.github.martinzitka.trailog.server.support.TEST_UA
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.TestUser
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.json
import io.github.martinzitka.trailog.server.support.jsonBody
import io.github.martinzitka.trailog.server.support.login
import io.github.martinzitka.trailog.server.support.loginMobile
import io.github.martinzitka.trailog.server.support.me
import io.github.martinzitka.trailog.server.support.postJson
import io.github.martinzitka.trailog.server.support.randomPassword
import io.github.martinzitka.trailog.server.support.refreshCookieValue
import io.github.martinzitka.trailog.server.support.refreshMobile
import io.github.martinzitka.trailog.server.support.rotate
import io.github.martinzitka.trailog.server.support.str
import io.github.martinzitka.trailog.server.support.testAuthConfig
import io.github.martinzitka.trailog.server.support.testConfig
import io.github.martinzitka.trailog.server.support.testJwtSecret
import io.github.martinzitka.trailog.server.support.testUsers
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthFlowTest {
    private val webOrigin = "https://app.trailog.test"

    private suspend fun HttpClient.webRefresh(
        cookie: String?,
        origin: String? = webOrigin,
        clientHeader: String? = "web",
    ): HttpResponse = post("/api/v1/auth/refresh") {
        header(HttpHeaders.UserAgent, TEST_UA)
        if (cookie != null) header(HttpHeaders.Cookie, "$REFRESH_COOKIE=$cookie")
        if (origin != null) header(HttpHeaders.Origin, origin)
        if (clientHeader != null) header(CLIENT_HEADER, clientHeader)
    }

    @Test
    fun `mobile login returns both tokens in the body and no cookie`() = withServer {
        val user = createTestUser()
        val response = client.login(user, "mobile")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.jsonBody()
        assertEquals(setOf("accessToken", "refreshToken", "expiresIn"), body.keys)
        assertEquals("900", body.str("expiresIn"))
        assertNull(response.headers[HttpHeaders.SetCookie])

        val me = client.me(body.str("accessToken"))
        assertEquals(HttpStatusCode.OK, me.status)
        val meBody = me.jsonBody()
        assertEquals(user.id.toString(), meBody.str("id"))
        assertEquals(user.username, meBody.str("username"))
        assertEquals("user", meBody.str("role"))
    }

    @Test
    fun `web login sets the refresh cookie with exact attributes and keeps the token out of the body`() {
        val clock = MutableClock()
        withServer(testConfig(corsOrigins = listOf(webOrigin)), clock) {
            val user = createTestUser()
            val response = client.login(user, "web")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(setOf("accessToken", "expiresIn"), response.jsonBody().keys)

            val cookies = response.headers.getAll(HttpHeaders.SetCookie)!!
            assertEquals(1, cookies.size)
            val token = response.refreshCookieValue()!!
            assertEquals(43, token.length) // 256 bits, base64url, no padding
            assertEquals(
                "$REFRESH_COOKIE=$token; Max-Age=${AuthLimits.REFRESH_IDLE.seconds}; Path=/; Secure; HttpOnly; SameSite=Strict",
                cookies.single(),
            )

            // The cookie refreshes on the web channel and rotates.
            val refreshed = client.webRefresh(token)
            assertEquals(HttpStatusCode.OK, refreshed.status)
            assertEquals(setOf("accessToken", "expiresIn"), refreshed.jsonBody().keys)
            val next = refreshed.refreshCookieValue()!!
            assertNotEquals(token, next)
        }
    }

    @Test
    fun `wrong password, unknown user and malformed input are refused alike`() = withServer {
        val user = createTestUser()
        val wrong = client.postJson(
            "/api/v1/auth/login",
            json("username" to user.username, "password" to randomPassword(), "clientType" to "mobile"),
        )
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertEquals("""{"error":"invalid_credentials"}""", wrong.jsonBody().toString())

        val unknown = client.postJson(
            "/api/v1/auth/login",
            json("username" to "nobody-${UUID.randomUUID()}", "password" to randomPassword(), "clientType" to "mobile"),
        )
        assertEquals(HttpStatusCode.Unauthorized, unknown.status)
        assertEquals("""{"error":"invalid_credentials"}""", unknown.jsonBody().toString())

        val badClient = client.postJson(
            "/api/v1/auth/login",
            json("username" to user.username, "password" to user.password, "clientType" to "desktop"),
        )
        assertEquals(HttpStatusCode.BadRequest, badClient.status)

        val extraField = client.postJson(
            "/api/v1/auth/login",
            """{"username":"${user.username}","password":"${user.password}","clientType":"mobile","admin":true}""",
        )
        assertEquals(HttpStatusCode.BadRequest, extraField.status)
        assertEquals("""{"error":"bad_request"}""", extraField.jsonBody().toString())
    }

    @Test
    fun `after five failures even the right password is refused`() = withServer {
        val user = createTestUser()
        repeat(5) {
            val r = client.postJson(
                "/api/v1/auth/login",
                json("username" to user.username, "password" to randomPassword(), "clientType" to "mobile"),
            )
            assertEquals(HttpStatusCode.Unauthorized, r.status)
        }
        val sixth = client.login(user)
        assertEquals(HttpStatusCode.Unauthorized, sixth.status)
        assertEquals("""{"error":"invalid_credentials"}""", sixth.jsonBody().toString())
    }

    @Test
    fun `a successful login clears the failure count`() = withServer {
        val user = createTestUser()
        repeat(4) {
            client.postJson(
                "/api/v1/auth/login",
                json("username" to user.username, "password" to randomPassword(), "clientType" to "mobile"),
            )
        }
        client.loginMobile(user)
        repeat(4) {
            client.postJson(
                "/api/v1/auth/login",
                json("username" to user.username, "password" to randomPassword(), "clientType" to "mobile"),
            )
        }
        assertEquals(HttpStatusCode.OK, client.login(user).status)
    }

    @Test
    fun `a disabled user cannot sign in, and their existing tokens stop working`() = withServer {
        val user = createTestUser()
        val tokens = client.loginMobile(user)
        assertEquals(HttpStatusCode.OK, client.me(tokens.access).status)

        testUsers.setDisabled(user.id, true, Instant.now())

        assertEquals(HttpStatusCode.Unauthorized, client.me(tokens.access).status)
        assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(tokens.refresh).status)
        val login = client.login(user)
        assertEquals(HttpStatusCode.Unauthorized, login.status)
        assertEquals("""{"error":"invalid_credentials"}""", login.jsonBody().toString())
    }

    @Test
    fun `an account with no password cannot sign in with one`() = withServer {
        val username = "oidc-" + UUID.randomUUID().toString().take(8)
        testUsers.create(username, passwordHash = null)
        val r = client.postJson(
            "/api/v1/auth/login",
            json("username" to username, "password" to randomPassword(), "clientType" to "mobile"),
        )
        assertEquals(HttpStatusCode.Unauthorized, r.status)
    }

    @Test
    fun `logout ends the session at once, access token included, and is idempotent`() = withServer {
        val user = createTestUser()
        val tokens = client.loginMobile(user)
        val other = client.loginMobile(user)

        val out = client.postJson("/api/v1/auth/logout", json("refreshToken" to tokens.refresh))
        assertEquals(HttpStatusCode.NoContent, out.status)
        assertEquals(HttpStatusCode.Unauthorized, client.me(tokens.access).status)
        assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(tokens.refresh).status)

        val again = client.postJson("/api/v1/auth/logout", json("refreshToken" to tokens.refresh))
        assertEquals(HttpStatusCode.NoContent, again.status)

        // The user's other session is untouched.
        assertEquals(HttpStatusCode.OK, client.me(other.access).status)
    }

    @Test
    fun `web logout needs the CSRF guards and clears the cookie`() =
        withServer(testConfig(corsOrigins = listOf(webOrigin))) {
            val user = createTestUser()
            val login = client.login(user, "web")
            val access = login.jsonBody().str("accessToken")
            val cookie = login.refreshCookieValue()!!

            val noHeader = client.post("/api/v1/auth/logout") {
                header(HttpHeaders.Cookie, "$REFRESH_COOKIE=$cookie")
                header(HttpHeaders.Origin, webOrigin)
            }
            assertEquals(HttpStatusCode.Forbidden, noHeader.status)
            assertEquals(HttpStatusCode.OK, client.me(access).status)

            val out = client.post("/api/v1/auth/logout") {
                header(HttpHeaders.Cookie, "$REFRESH_COOKIE=$cookie")
                header(HttpHeaders.Origin, webOrigin)
                header(CLIENT_HEADER, "web")
            }
            assertEquals(HttpStatusCode.NoContent, out.status)
            assertEquals(
                "$REFRESH_COOKIE=; Max-Age=0; Path=/; Secure; HttpOnly; SameSite=Strict",
                out.headers[HttpHeaders.SetCookie],
            )
            assertEquals(HttpStatusCode.Unauthorized, client.me(access).status)
        }

    @Test
    fun `cookie refresh without the client header or from a foreign origin is forbidden`() =
        withServer(testConfig(corsOrigins = listOf(webOrigin))) {
            val user = createTestUser()
            val cookie = client.login(user, "web").refreshCookieValue()!!

            assertEquals(HttpStatusCode.Forbidden, client.webRefresh(cookie, clientHeader = null).status)
            assertEquals(HttpStatusCode.Forbidden, client.webRefresh(cookie, clientHeader = "mobile").status)
            assertEquals(HttpStatusCode.Forbidden, client.webRefresh(cookie, origin = null).status)
            // A foreign origin is stopped before the handler: by CORS, or by the handler's own check.
            assertEquals(HttpStatusCode.Forbidden, client.webRefresh(cookie, origin = "https://evil.example").status)

            // None of those used the token up.
            assertEquals(HttpStatusCode.OK, client.webRefresh(cookie).status)
        }

    @Test
    fun `a refresh token is accepted only on its own client type's channel`() =
        withServer(testConfig(corsOrigins = listOf(webOrigin))) {
            val user = createTestUser()
            val webCookie = client.login(user, "web").refreshCookieValue()!!
            val mobile = client.loginMobile(user)

            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(webCookie).status)
            assertEquals(HttpStatusCode.Unauthorized, client.webRefresh(mobile.refresh).status)

            // Neither attempt counted as a use.
            assertEquals(HttpStatusCode.OK, client.webRefresh(webCookie).status)
            assertEquals(HttpStatusCode.OK, client.refreshMobile(mobile.refresh).status)
        }

    @Test
    fun `access tokens are rejected when forged, for another audience, or expired`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val user = createTestUser()
            val tokens = client.loginMobile(user)
            val sid = JWT.decode(tokens.access).getClaim("sid").asString()

            fun token(secret: ByteArray = testJwtSecret, aud: String = TEST_PUBLIC_URL, iss: String = TEST_PUBLIC_URL) =
                JWT.create()
                    .withIssuer(iss)
                    .withAudience(aud)
                    .withSubject(user.id.toString())
                    .withClaim("sid", sid)
                    .withIssuedAt(Date.from(clock.instant()))
                    .withExpiresAt(Date.from(clock.instant().plusSeconds(600)))
                    .sign(Algorithm.HMAC256(secret))

            // The test's own construction is valid, so the failures below are about one field each.
            assertEquals(HttpStatusCode.OK, client.me(token()).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(token(secret = Secrets.token(48).toByteArray())).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(token(aud = "https://other.test")).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(token(iss = "https://other.test")).status)
            val none = JWT.create().withIssuer(TEST_PUBLIC_URL).withAudience(TEST_PUBLIC_URL)
                .withSubject(user.id.toString()).withClaim("sid", sid)
                .withExpiresAt(Date.from(clock.instant().plusSeconds(600))).sign(Algorithm.none())
            assertEquals(HttpStatusCode.Unauthorized, client.me(none).status)

            val unauth = client.get("/api/v1/me")
            assertEquals(HttpStatusCode.Unauthorized, unauth.status)
            assertEquals("""{"error":"unauthorized"}""", unauth.jsonBody().toString())

            clock.advance(AuthLimits.ACCESS_TOKEN.plusSeconds(1))
            assertEquals(HttpStatusCode.Unauthorized, client.me(tokens.access).status)
            // The refresh token still works and yields a fresh access token.
            val fresh = client.rotate(tokens.refresh)
            assertEquals(HttpStatusCode.OK, client.me(fresh.access).status)
        }
    }

    @Test
    fun `an access token naming another user's session is rejected`() = withServer {
        val a = createTestUser()
        val b = createTestUser()
        val aTokens = client.loginMobile(a)
        client.loginMobile(b)
        val aSid = JWT.decode(aTokens.access).getClaim("sid").asString()
        // Correctly signed, but sub and sid disagree: the session lookup is scoped by user.
        val forged = JWT.create()
            .withIssuer(TEST_PUBLIC_URL).withAudience(TEST_PUBLIC_URL)
            .withSubject(b.id.toString()).withClaim("sid", aSid)
            .withExpiresAt(Date.from(Instant.now().plusSeconds(600)))
            .sign(Algorithm.HMAC256(testJwtSecret))
        assertEquals(HttpStatusCode.Unauthorized, client.me(forged).status)
    }

    @Test
    fun `a refresh token unused for 30 days is dead`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            val tokens = client.loginMobile(createTestUser())
            clock.advance(AuthLimits.REFRESH_IDLE.plusSeconds(1))
            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(tokens.refresh).status)
        }
    }

    @Test
    fun `a session ends after 90 days however often it is refreshed`() {
        val clock = MutableClock()
        withServer(clock = clock) {
            var tokens = client.loginMobile(createTestUser())
            repeat(4) {
                clock.advance(Duration.ofDays(20))
                tokens = client.rotate(tokens.refresh)
            }
            // Day 80: refreshed tokens never outlive the session.
            clock.advance(Duration.ofDays(10).plusSeconds(1))
            assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(tokens.refresh).status)
            assertEquals(HttpStatusCode.Unauthorized, client.me(tokens.access).status)
        }
    }

    @Test
    fun `changing the password revokes every other session and keeps this one`() = withServer {
        val user = createTestUser()
        val here = client.loginMobile(user)
        val elsewhere = client.loginMobile(user)
        val newPassword = randomPassword()

        val wrong = client.postJson(
            "/api/v1/auth/password",
            json("currentPassword" to randomPassword(), "newPassword" to newPassword),
            bearer = here.access,
        )
        assertEquals(HttpStatusCode.Forbidden, wrong.status)

        val weak = client.postJson(
            "/api/v1/auth/password",
            json("currentPassword" to user.password, "newPassword" to "short"),
            bearer = here.access,
        )
        assertEquals(HttpStatusCode.BadRequest, weak.status)
        assertEquals("""{"error":"password_too_short"}""", weak.jsonBody().toString())

        val ok = client.postJson(
            "/api/v1/auth/password",
            json("currentPassword" to user.password, "newPassword" to newPassword),
            bearer = here.access,
        )
        assertEquals(HttpStatusCode.NoContent, ok.status)

        assertEquals(HttpStatusCode.OK, client.me(here.access).status)
        assertEquals(HttpStatusCode.Unauthorized, client.me(elsewhere.access).status)
        assertEquals(HttpStatusCode.Unauthorized, client.refreshMobile(elsewhere.refresh).status)

        assertEquals(HttpStatusCode.Unauthorized, client.login(user).status)
        val relogin = client.login(
            TestUser(user.id, user.username, newPassword),
        )
        assertEquals(HttpStatusCode.OK, relogin.status)
    }

    @Test
    fun `password change without an access token is unauthorized`() = withServer {
        val r = client.postJson("/api/v1/auth/password", json("currentPassword" to "x", "newPassword" to "y"))
        assertEquals(HttpStatusCode.Unauthorized, r.status)
    }

    @Test
    fun `a hash with old parameters is upgraded on sign-in`() = withServer {
        val password = randomPassword()
        val old = PasswordHasher(PasswordHasher.Params(memory = 8_192, iterations = 1, parallelism = 1))
        val username = "old-" + UUID.randomUUID().toString().take(8)
        val created = testUsers.create(username, old.hash(password))
        assertTrue(PasswordHasher().needsRehash(created.passwordHash!!))

        val r = client.postJson(
            "/api/v1/auth/login",
            json("username" to username, "password" to password, "clientType" to "mobile"),
        )
        assertEquals(HttpStatusCode.OK, r.status)
        assertFalse(PasswordHasher().needsRehash(testUsers.findById(created.id)!!.passwordHash!!))
    }

    @Test
    fun `with password login off, the password routes do not exist`() =
        withServer(testConfig(auth = testAuthConfig(passwordLogin = false))) {
            val user = createTestUser()
            assertEquals(HttpStatusCode.NotFound, client.login(user).status)
            val register = client.postJson(
                "/api/v1/auth/register",
                json("inviteCode" to "x", "username" to "someone", "password" to randomPassword(), "clientType" to "mobile"),
            )
            assertEquals(HttpStatusCode.NotFound, register.status)
            // Sessions from elsewhere (the CLI's break-glass, later the identity provider) still work.
            val tokens = TokenService(testAuthConfig(), SessionStore(TestDatabase.dataSource), Clock.systemUTC())
                .startSession(user.id, ClientType.MOBILE, TEST_UA)
            assertEquals(HttpStatusCode.OK, client.me(tokens.accessToken).status)
            val pw = client.postJson(
                "/api/v1/auth/password",
                json("currentPassword" to user.password, "newPassword" to randomPassword()),
                bearer = tokens.accessToken,
            )
            assertEquals(HttpStatusCode.NotFound, pw.status)
            assertEquals(HttpStatusCode.OK, client.refreshMobile(tokens.refreshToken.value).status)
        }

    @Test
    fun `the auth routes are rate limited per client address`() = withServer {
        val responses = (1..AuthLimits.RATE_LIMIT_REQUESTS + 1).map {
            client.refreshMobile(Secrets.token())
        }
        val statuses = responses.map { it.status }
        assertEquals("""{"error":"rate_limited"}""", responses.last().bodyAsText())
        assertTrue(statuses.take(AuthLimits.RATE_LIMIT_REQUESTS).all { it == HttpStatusCode.Unauthorized }, "$statuses")
        assertEquals(HttpStatusCode.TooManyRequests, statuses.last())
        // Routes outside /auth are not limited by it.
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }

    @Test
    fun `sessions list marks the current one and delete revokes it`() = withServer {
        val user = createTestUser()
        val one = client.loginMobile(user)
        val two = client.loginMobile(user, ua = "Other/2.0")
        val sessions = client.get("/api/v1/auth/sessions") { bearerAuth(one.access) }
        assertEquals(HttpStatusCode.OK, sessions.status)
        val list = sessions.jsonBody()["sessions"].toString()
        val sidOne = JWT.decode(one.access).getClaim("sid").asString()
        val sidTwo = JWT.decode(two.access).getClaim("sid").asString()
        assertTrue(sidOne in list && sidTwo in list)
        assertTrue("\"current\":true" in list && "Other/2.0" in list)

        val del = client.deleteSession(sidTwo, one.access)
        assertEquals(HttpStatusCode.NoContent, del.status)
        assertEquals(HttpStatusCode.Unauthorized, client.me(two.access).status)
        assertEquals(HttpStatusCode.NotFound, client.deleteSession(sidTwo, one.access).status)
        assertEquals(HttpStatusCode.NotFound, client.deleteSession("not-a-uuid", one.access).status)
        assertNotNull(client.me(one.access).takeIf { it.status == HttpStatusCode.OK })
    }

    private suspend fun HttpClient.deleteSession(id: String, access: String): HttpResponse =
        delete("/api/v1/auth/sessions/$id") { bearerAuth(access) }
}
