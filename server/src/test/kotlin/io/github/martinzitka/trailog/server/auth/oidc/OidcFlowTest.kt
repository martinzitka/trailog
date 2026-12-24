package io.github.martinzitka.trailog.server.auth.oidc

import io.github.martinzitka.trailog.server.auth.CLIENT_HEADER
import io.github.martinzitka.trailog.server.auth.REFRESH_COOKIE
import io.github.martinzitka.trailog.server.cli.AdminCli
import io.github.martinzitka.trailog.server.cli.Command
import io.github.martinzitka.trailog.server.cli.PasswordInput
import io.github.martinzitka.trailog.server.config.OidcConfig
import io.github.martinzitka.trailog.server.support.FakeIdp
import io.github.martinzitka.trailog.server.support.MOBILE_REDIRECT
import io.github.martinzitka.trailog.server.support.MutableClock
import io.github.martinzitka.trailog.server.support.OIDC_WEB_ORIGIN
import io.github.martinzitka.trailog.server.support.Pkce
import io.github.martinzitka.trailog.server.support.TEST_PUBLIC_URL
import io.github.martinzitka.trailog.server.support.TEST_UA
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.WEB_REDIRECT
import io.github.martinzitka.trailog.server.support.browser
import io.github.martinzitka.trailog.server.support.createTestUser
import io.github.martinzitka.trailog.server.support.jsonBody
import io.github.martinzitka.trailog.server.support.location
import io.github.martinzitka.trailog.server.support.login
import io.github.martinzitka.trailog.server.support.me
import io.github.martinzitka.trailog.server.support.oidcExchange
import io.github.martinzitka.trailog.server.support.oidcLand
import io.github.martinzitka.trailog.server.support.oidcSignInMobile
import io.github.martinzitka.trailog.server.support.oidcStart
import io.github.martinzitka.trailog.server.support.oidcTestConfig
import io.github.martinzitka.trailog.server.support.queryLong
import io.github.martinzitka.trailog.server.support.queryOne
import io.github.martinzitka.trailog.server.support.refreshCookieValue
import io.github.martinzitka.trailog.server.support.str
import io.github.martinzitka.trailog.server.support.testAuthConfig
import io.github.martinzitka.trailog.server.support.testConfig
import io.github.martinzitka.trailog.server.support.testUsers
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import java.io.OutputStream
import java.io.PrintStream
import java.net.ServerSocket
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ADR 0030 end to end: the server against [FakeIdp], over HTTP, with a real database. */
class OidcFlowTest {
    private val db = TestDatabase.dataSource

    private fun usersNamed(username: String): Long =
        db.queryLong("SELECT count(*) FROM users WHERE lower(username) = lower(?)", username)

    private fun identities(subject: String): Long =
        db.queryLong("SELECT count(*) FROM user_identities WHERE subject = ?", subject)

    private fun userIdOf(subject: String): UUID =
        db.queryOne("SELECT user_id FROM user_identities WHERE issuer = ? AND subject = ?", idp.issuer, subject) as UUID

    private fun sessionMethod(userId: UUID): String =
        db.queryOne("SELECT method FROM auth_sessions WHERE user_id = ? ORDER BY created_at DESC LIMIT 1", userId) as String

    // --- Happy paths ----------------------------------------------------------------------

    @Test
    fun `mobile sign-in creates the account and yields a working oidc session`() = withServer(oidcTestConfig(idp)) {
        val browser = browser()
        val person = FakeIdp.Person(name = "Jana Nováková")
        val landing = browser.oidcLand(idp, person)
        assertEquals(setOf("code", "state"), landing.params.keys)
        assertEquals(landing.clientState, landing.params["state"])

        val response = browser.oidcExchange(landing.code!!, landing.pkce.verifier)
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.jsonBody()
        assertEquals(setOf("accessToken", "refreshToken", "expiresIn"), body.keys)
        assertNull(response.headers[HttpHeaders.SetCookie])

        val me = browser.me(body.str("accessToken")).jsonBody()
        val userId = userIdOf(person.subject)
        assertEquals(userId.toString(), me.str("id"))
        assertEquals(person.preferredUsername, me.str("username"))
        assertEquals("Jana Nováková", me.str("displayName"))
        assertEquals("user", me.str("role"))
        assertEquals("oidc", sessionMethod(userId))
        assertNull(testUsers.findById(userId)!!.passwordHash)
        assertNotNull(db.queryOne("SELECT last_login_at FROM user_identities WHERE subject = ?", person.subject))
    }

    @Test
    fun `web sign-in sets the refresh cookie, and the cookie refreshes`() = withServer(oidcTestConfig(idp)) {
        val browser = browser()
        val person = FakeIdp.Person()
        val landing = browser.oidcLand(idp, person, clientType = "web")
        val response = browser.oidcExchange(landing.code!!, landing.pkce.verifier, "web")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(setOf("accessToken", "expiresIn"), response.jsonBody().keys)
        val cookie = assertNotNull(response.refreshCookieValue())
        assertEquals(HttpStatusCode.OK, browser.me(response.jsonBody().str("accessToken")).status)
        assertEquals("oidc", sessionMethod(userIdOf(person.subject)))

        val refreshed = browser.post("/api/v1/auth/refresh") {
            header(HttpHeaders.Cookie, "$REFRESH_COOKIE=$cookie")
            header(HttpHeaders.Origin, OIDC_WEB_ORIGIN)
            header(CLIENT_HEADER, "web")
        }
        assertEquals(HttpStatusCode.OK, refreshed.status)
    }

    @Test
    fun `a web redirect on the server's own origin, and the debug app's redirect, are accepted`() =
        withServer(oidcTestConfig(idp)) {
            val browser = browser()
            browser.oidcLand(idp, clientType = "web", redirectUri = "$TEST_PUBLIC_URL/app/signed-in?x=1").also {
                assertTrue(it.location.startsWith("$TEST_PUBLIC_URL/app/signed-in?x=1&code="), it.location)
            }
            browser.oidcLand(idp, redirectUri = "io.github.martinzitka.trailog.debug:/oauth2redirect")
        }

    @Test
    fun `the same subject reaches the same account, linked by subject and not by name`() =
        withServer(oidcTestConfig(idp)) {
            val browser = browser()
            val first = FakeIdp.Person()
            val a = browser.oidcSignInMobile(idp, first)
            val again = browser.oidcSignInMobile(idp, first)
            val idA = browser.me(a.access).jsonBody().str("id")
            assertEquals(idA, browser.me(again.access).jsonBody().str("id"))
            assertEquals(1, identities(first.subject))

            // Another person at the provider with the same name, differing only in case.
            val twin = FakeIdp.Person(preferredUsername = first.preferredUsername!!.uppercase())
            val b = browser.me(browser.oidcSignInMobile(idp, twin).access).jsonBody()
            assertNotEquals(idA, b.str("id"))
            assertEquals(first.preferredUsername.uppercase() + "-2", b.str("username"))
        }

    @Test
    fun `an existing local account is not taken over by a provider user of the same name`() =
        withServer(oidcTestConfig(idp)) {
            val local = createTestUser()
            val browser = browser()
            val me = browser.me(browser.oidcSignInMobile(idp, FakeIdp.Person(preferredUsername = local.username)).access).jsonBody()
            assertNotEquals(local.id.toString(), me.str("id"))
            assertEquals(local.username + "-2", me.str("username"))
        }

    @Test
    fun `an account linked with the CLI is reached through the provider`() = withServer(oidcTestConfig(idp)) {
        val local = createTestUser()
        val person = FakeIdp.Person()
        val cli = AdminCli(db, PasswordInput.firstLine("".reader().buffered()), PrintStream(OutputStream.nullOutputStream()), System.err)
        assertEquals(0, cli.run(Command.LinkIdentity(local.username, idp.issuer, person.subject)))
        val browser = browser()
        val me = browser.me(browser.oidcSignInMobile(idp, person).access).jsonBody()
        assertEquals(local.id.toString(), me.str("id"))
        assertEquals(local.username, me.str("username"))
    }

    @Test
    fun `password login off and the identity provider on`() =
        withServer(oidcTestConfig(idp, passwordLogin = false)) {
            val browser = browser()
            val methods = browser.get("/api/v1/auth/methods").jsonBody()
            assertEquals("false", methods.str("password"))
            assertEquals("Authentik", methods.getValue("oidc").jsonObject.str("displayName"))
            assertEquals(HttpStatusCode.NotFound, browser.login(createTestUser()).status)
            val tokens = browser.oidcSignInMobile(idp)
            assertEquals(HttpStatusCode.OK, browser.me(tokens.access).status)
        }

    // --- Group gate and disabled accounts ---------------------------------------------------

    @Test
    fun `a required group missing from the claims refuses sign-in and creates nobody`() =
        withServer(oidcTestConfig(idp, requiredGroup = "trailog-users")) {
            val browser = browser()
            val outsider = FakeIdp.Person(groups = listOf("family"))
            assertEquals("not_in_group", browser.oidcLand(idp, outsider).error)
            val noGroups = FakeIdp.Person(groups = null, userinfoGroups = null)
            assertEquals("not_in_group", browser.oidcLand(idp, noGroups).error)
            for (p in listOf(outsider, noGroups)) {
                assertEquals(0, usersNamed(p.preferredUsername!!))
                assertEquals(0, identities(p.subject))
            }
        }

    @Test
    fun `the required group is taken from the ID token, or else from userinfo`() =
        withServer(oidcTestConfig(idp, requiredGroup = "trailog-users")) {
            val browser = browser()
            browser.oidcSignInMobile(idp, FakeIdp.Person(groups = listOf("family", "trailog-users")))
            val before = idp.userinfoRequests
            browser.oidcSignInMobile(idp, FakeIdp.Person(groups = null, userinfoGroups = listOf("trailog-users")))
            assertEquals(before + 1, idp.userinfoRequests)
        }

    @Test
    fun `a disabled linked account is refused at the callback and at the exchange`() = withServer(oidcTestConfig(idp)) {
        val browser = browser()
        val person = FakeIdp.Person()
        browser.oidcSignInMobile(idp, person)
        val userId = userIdOf(person.subject)

        // Disabled between the callback and the exchange.
        val landing = browser.oidcLand(idp, person)
        testUsers.setDisabled(userId, true, Instant.now())
        assertEquals(HttpStatusCode.BadRequest, browser.oidcExchange(landing.code!!, landing.pkce.verifier).status)

        // Disabled before signing in.
        assertEquals("account_disabled", browser.oidcLand(idp, person).error)
    }

    // --- ID token validation ------------------------------------------------------------

    @Test
    fun `an ID token that fails validation signs nobody in`() = withServer(oidcTestConfig(idp)) {
        val browser = browser()
        val tweaks = mapOf(
            "wrong nonce" to FakeIdp.Tweak(nonce = "not-the-nonce"),
            "wrong audience" to FakeIdp.Tweak(audience = "someone-else"),
            "wrong issuer" to FakeIdp.Tweak(issuer = "https://evil.example/application/o/trailog/"),
            "expired" to FakeIdp.Tweak(expired = true),
            "bad signature" to FakeIdp.Tweak(badSignature = true),
            "alg none" to FakeIdp.Tweak(algNone = true),
            "HS256 keyed with the client secret" to FakeIdp.Tweak(hs256 = true),
        )
        for ((label, tweak) in tweaks) {
            val person = FakeIdp.Person()
            val landing = browser.oidcLand(idp, person, tweak)
            assertEquals("idp_error", landing.error, label)
            assertNull(landing.code, label)
            assertEquals(0, identities(person.subject), label)
            assertEquals(0, usersNamed(person.preferredUsername!!), label)
        }
    }

    @Test
    fun `a provider that offers only HMAC-signed ID tokens is treated as unavailable`() {
        FakeIdp(signingAlgs = listOf("HS256")).use { hmacOnly ->
            withServer(oidcTestConfig(hmacOnly)) {
                val start = browser().oidcStart()
                assertEquals(HttpStatusCode.ServiceUnavailable, start.status)
                assertEquals("idp_unavailable", start.jsonBody().str("error"))
            }
        }
    }

    // --- State ----------------------------------------------------------------------------

    @Test
    fun `unknown, replayed and expired states are refused without a redirect`() {
        val clock = MutableClock()
        withServer(oidcTestConfig(idp), clock) {
            val browser = browser()
            suspend fun assertRefused(path: String) {
                val r = browser.get(path)
                assertEquals(HttpStatusCode.BadRequest, r.status, path)
                assertNull(r.headers[HttpHeaders.Location])
                assertEquals("invalid_state", r.jsonBody().str("error"))
            }

            assertRefused("/api/v1/auth/oidc/callback?code=x&state=nope")
            assertRefused("/api/v1/auth/oidc/callback?code=x")

            // Replayed: the first callback consumes the state.
            val callback = idp.authorize(browser.oidcStart().location())
            assertEquals(HttpStatusCode.Found, browser.get(callback).status)
            assertRefused(callback)

            // Expired: ten minutes at the provider is the limit.
            val late = idp.authorize(browser.oidcStart().location())
            clock.advance(OidcLimits.STATE.plusSeconds(1))
            assertRefused(late)
        }
    }

    @Test
    fun `provider errors reach the client as stable codes`() = withServer(oidcTestConfig(idp)) {
        val browser = browser()
        suspend fun land(query: String): Map<String, String> {
            val state = idp.stateOf(browser.oidcStart(state = null).location())
            val r = browser.get("/api/v1/auth/oidc/callback?state=$state&$query")
            assertEquals(HttpStatusCode.Found, r.status)
            assertTrue(r.location().startsWith("$MOBILE_REDIRECT?"))
            return FakeIdp.query(r.location())
        }
        assertEquals(mapOf("error" to "access_denied"), land("error=access_denied&error_description=User+said+no"))
        assertEquals(mapOf("error" to "idp_error"), land("error=server_error&error_description=%3Cscript%3E"))
        assertEquals(mapOf("error" to "invalid_request"), land("x=1"))
    }

    // --- Login codes ------------------------------------------------------------------------

    @Test
    fun `a login code needs the right verifier and client type, works once, and expires`() {
        val clock = MutableClock()
        withServer(oidcTestConfig(idp), clock) {
            val browser = browser()
            val person = FakeIdp.Person()

            // A wrong verifier burns the code: the right one afterwards is too late.
            val wrong = browser.oidcLand(idp, person)
            val bad = browser.oidcExchange(wrong.code!!, Pkce().verifier)
            assertEquals(HttpStatusCode.BadRequest, bad.status)
            assertEquals("invalid_grant", bad.jsonBody().str("error"))
            assertEquals(HttpStatusCode.BadRequest, browser.oidcExchange(wrong.code!!, wrong.pkce.verifier).status)

            // Replay.
            val once = browser.oidcLand(idp, person)
            assertEquals(HttpStatusCode.OK, browser.oidcExchange(once.code!!, once.pkce.verifier).status)
            assertEquals(HttpStatusCode.BadRequest, browser.oidcExchange(once.code!!, once.pkce.verifier).status)

            // Expiry.
            val slow = browser.oidcLand(idp, person)
            clock.advance(OidcLimits.LOGIN_CODE.plusSeconds(1))
            assertEquals(HttpStatusCode.BadRequest, browser.oidcExchange(slow.code!!, slow.pkce.verifier).status)

            // Minted for mobile, presented by a web client.
            val mobile = browser.oidcLand(idp, person)
            assertEquals(HttpStatusCode.BadRequest, browser.oidcExchange(mobile.code!!, mobile.pkce.verifier, "web").status)

            // Malformed input is refused the same way.
            assertEquals(HttpStatusCode.BadRequest, browser.oidcExchange("x", "short").status)
        }
    }

    @Test
    fun `a login code is bound to its user and its client's verifier`() = withServer(oidcTestConfig(idp)) {
        val browser = browser()
        val alice = FakeIdp.Person()
        val bob = FakeIdp.Person()
        val a = browser.oidcLand(idp, alice)
        val b = browser.oidcLand(idp, bob)

        // Swapped verifiers: neither code yields a session for anyone.
        assertEquals(HttpStatusCode.BadRequest, browser.oidcExchange(a.code!!, b.pkce.verifier).status)
        assertEquals(HttpStatusCode.BadRequest, browser.oidcExchange(b.code!!, a.pkce.verifier).status)

        // Fresh codes with their own verifiers yield exactly their own user.
        val a2 = browser.oidcLand(idp, alice)
        val b2 = browser.oidcLand(idp, bob)
        val asA = browser.oidcExchange(a2.code!!, a2.pkce.verifier).jsonBody().str("accessToken")
        val asB = browser.oidcExchange(b2.code!!, b2.pkce.verifier).jsonBody().str("accessToken")
        assertEquals(userIdOf(alice.subject).toString(), browser.me(asA).jsonBody().str("id"))
        assertEquals(userIdOf(bob.subject).toString(), browser.me(asB).jsonBody().str("id"))
    }

    // --- Start validation -----------------------------------------------------------------

    @Test
    fun `start refuses redirect targets outside the allowlist, with no redirect`() = withServer(oidcTestConfig(idp)) {
        val browser = browser()
        val refused = listOf(
            browser.oidcStart(clientType = "web", redirectUri = "https://evil.example/cb"),
            browser.oidcStart(clientType = "web", redirectUri = "https://app.trailog.test.evil.example/cb"),
            browser.oidcStart(clientType = "web", redirectUri = "https://app.trailog.test@evil.example/cb"),
            browser.oidcStart(clientType = "web", redirectUri = "$WEB_REDIRECT#frag"),
            browser.oidcStart(clientType = "web", redirectUri = "javascript:alert(1)"),
            browser.oidcStart(clientType = "web", redirectUri = MOBILE_REDIRECT),
            browser.oidcStart(clientType = "mobile", redirectUri = "evil:/oauth2redirect"),
            browser.oidcStart(clientType = "mobile", redirectUri = "io.github.martinzitka.trailog:/elsewhere"),
            browser.oidcStart(clientType = "mobile", redirectUri = WEB_REDIRECT),
            browser.oidcStart(clientType = "mobile", redirectUri = null),
            browser.oidcStart(clientType = "desktop"),
            browser.oidcStart(method = "plain"),
            browser.oidcStart(method = null),
            browser.oidcStart(state = "has spaces"),
        )
        refused.forEachIndexed { i, r ->
            assertEquals(HttpStatusCode.BadRequest, r.status, "case $i")
            assertNull(r.headers[HttpHeaders.Location], "case $i")
            assertEquals("invalid_request", r.jsonBody().str("error"))
        }
    }

    // --- Configuration --------------------------------------------------------------------

    @Test
    fun `without an identity provider the OIDC routes do not exist`() = withServer(testConfig()) {
        val browser = browser()
        val methods = browser.get("/api/v1/auth/methods").jsonBody()
        assertEquals("true", methods.str("password"))
        assertEquals(JsonNull, methods["oidc"])
        assertEquals(HttpStatusCode.NotFound, browser.oidcStart().status)
        assertEquals(HttpStatusCode.NotFound, browser.get("/api/v1/auth/oidc/callback?code=x&state=y").status)
        assertEquals(HttpStatusCode.NotFound, browser.oidcExchange("x", Pkce().verifier).status)
    }

    @Test
    fun `a provider that is down does not stop the server, and starting a sign-in is a 503`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val down = OidcConfig("http://127.0.0.1:$closedPort/application/o/trailog/", "id", "secret-${UUID.randomUUID()}")
        withServer(testConfig(auth = testAuthConfig(oidc = down))) {
            val browser = browser()
            assertEquals(HttpStatusCode.OK, browser.get("/health").status)
            assertEquals(HttpStatusCode.OK, browser.get("/api/v1/auth/methods").status)
            val start = browser.oidcStart()
            assertEquals(HttpStatusCode.ServiceUnavailable, start.status)
            assertEquals("idp_unavailable", start.jsonBody().str("error"))
            assertFalse(start.headers.contains(HttpHeaders.Location))
        }
    }

    @Test
    fun `the user agent is recorded on the oidc session`() = withServer(oidcTestConfig(idp)) {
        val browser = browser()
        val person = FakeIdp.Person()
        browser.oidcSignInMobile(idp, person)
        assertEquals(
            TEST_UA,
            db.queryOne("SELECT user_agent FROM auth_sessions WHERE user_id = ? LIMIT 1", userIdOf(person.subject)),
        )
    }

    companion object {
        private val idp = FakeIdp()

        @JvmStatic
        @AfterAll
        fun stopIdp() = idp.close()    }
}
