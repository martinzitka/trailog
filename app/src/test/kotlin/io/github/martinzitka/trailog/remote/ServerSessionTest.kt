package io.github.martinzitka.trailog.remote

import io.ktor.client.call.body
import io.ktor.client.request.url
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.SSLHandshakeException

/**
 * [ServerSession] against an in-memory server on Ktor's MockEngine: sign-in, the authenticated
 * call with refresh-on-401, single-flight refresh, refresh failure, sign-out and the browser
 * sign-in's PKCE and state handling. Plain JVM; no Android types are touched.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerSessionTest {

    private val server = FakeServer()
    private val serverUrl = (ServerUrl.parse(server.base) as ServerUrl.Parsed.Valid).url
    private val tokens = FakeTokenStore()
    private val prefs = FakeAccountPrefs()
    private var now = 1_000_000L

    private val alice = Account("u1", "alice", "Alice", "user")

    private fun session(dispatcher: CoroutineDispatcher) = ServerSession(
        tokens = tokens,
        prefs = prefs,
        engine = server.engine,
        redirectUri = REDIRECT,
        io = dispatcher,
        scope = CoroutineScope(dispatcher),
        clock = { now },
    )

    private fun signedIn(access: String = "access-1", refresh: String = "refresh-1") {
        tokens.tokens = TokenPair(access, refresh)
        prefs.serverUrl = serverUrl.value
        prefs.account = alice
    }

    private suspend fun ServerSession.me() = authorized(HttpMethod.Get, "api/v1/me") { it.body<Account>() }

    // ---- startup ----

    @Test fun `stored tokens and account load as signed in`() = runTest {
        signedIn()
        val s = session(UnconfinedTestDispatcher(testScheduler))
        assertEquals(AccountState.SignedIn(serverUrl, alice), s.state.value)
    }

    @Test fun `nothing stored loads as signed out, remembering the last server`() = runTest {
        prefs.serverUrl = serverUrl.value
        val s = session(UnconfinedTestDispatcher(testScheduler))
        assertEquals(AccountState.SignedOut(serverUrl), s.state.value)
    }

    @Test fun `an account whose tokens could not be decrypted loads as signed out with a notice`() = runTest {
        // What EncryptedTokenStore yields after the Keystore key was invalidated: no tokens.
        prefs.serverUrl = serverUrl.value
        prefs.account = alice
        val s = session(UnconfinedTestDispatcher(testScheduler))
        assertEquals(AccountState.SignedOut(serverUrl, SignedOutNotice.SessionEnded), s.state.value)
        assertNull(prefs.account)
    }

    @Test fun `half a session is no session`() = runTest {
        tokens.tokens = TokenPair("a", "r")
        prefs.serverUrl = serverUrl.value
        val s = session(UnconfinedTestDispatcher(testScheduler))
        assertEquals(AccountState.SignedOut(serverUrl), s.state.value)
        assertNull("tokens without an account are cleared", tokens.tokens)
    }

    // ---- methods and password sign-in ----

    @Test fun `methods are read from the server`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        val result = s.authMethods(serverUrl)
        assertEquals(ApiResult.Success(AuthMethods(password = true, oidc = OidcMethod("Authentik"))), result)
    }

    @Test fun `a server without the methods route is not a Trailog server`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        val other = (ServerUrl.parse("https://trailog.example.org/wrong") as ServerUrl.Parsed.Valid).url
        assertEquals(ApiResult.Failure(ApiError.NotTrailog), s.authMethods(other))
    }

    @Test fun `no connection is a network error`() = runTest {
        server.offline = true
        val s = session(UnconfinedTestDispatcher(testScheduler))
        assertEquals(ApiResult.Failure(ApiError.Network), s.authMethods(serverUrl))
    }

    @Test fun `password sign-in stores the pair and the account and is signed in`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))

        val result = s.signInWithPassword(serverUrl, "alice", server.password)

        assertEquals(ApiResult.Success(alice), result)
        assertEquals(AccountState.SignedIn(serverUrl, alice), s.state.value)
        assertEquals(server.validAccess, tokens.tokens?.accessToken)
        assertEquals(server.validRefresh, tokens.tokens?.refreshToken)
        assertEquals(serverUrl.value, prefs.serverUrl)
        assertEquals(alice, prefs.account)

        val login = server.requestsTo("/api/v1/auth/login").single()
        val body = FakeServer.body(login)
        assertEquals("mobile", body["clientType"]?.jsonPrimitive?.content)
        assertEquals("alice", body["username"]?.jsonPrimitive?.content)
        assertEquals(USER_AGENT, login.headers[HttpHeaders.UserAgent])
    }

    @Test fun `a wrong password stores nothing and says why`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))

        val result = s.signInWithPassword(serverUrl, "alice", "wrong")

        assertEquals(ApiResult.Failure(ApiError.Http(401, "invalid_credentials")), result)
        assertNull(tokens.tokens)
        assertNull(prefs.account)
        assertTrue(s.state.value is AccountState.SignedOut)
    }

    @Test fun `a sign-in the phone cannot store is not kept, and is retired on the server`() = runTest {
        tokens.failWrites = true
        val s = session(UnconfinedTestDispatcher(testScheduler))

        assertEquals(ApiResult.Failure(ApiError.Storage), s.signInWithPassword(serverUrl, "alice", server.password))

        assertTrue(s.state.value is AccountState.SignedOut)
        assertNull(prefs.account)
        assertEquals(1, server.requestsTo("/api/v1/auth/logout").size)
    }

    // ---- authenticated calls and refresh ----

    @Test fun `an authorized call carries the access token`() = runTest {
        signedIn()
        val s = session(UnconfinedTestDispatcher(testScheduler))

        assertEquals(ApiResult.Success(alice), s.me())
        assertEquals("Bearer access-1", server.requestsTo("/api/v1/me").single().headers[HttpHeaders.Authorization])
        assertEquals(0, server.refreshCalls.get())
    }

    @Test fun `a 401 refreshes once, stores the new pair, and retries`() = runTest {
        signedIn(access = "expired")
        val s = session(UnconfinedTestDispatcher(testScheduler))

        assertEquals(ApiResult.Success(alice), s.me())

        assertEquals(1, server.refreshCalls.get())
        assertEquals("refresh-1", FakeServer.body(server.requestsTo("/api/v1/auth/refresh").single())["refreshToken"]?.jsonPrimitive?.content)
        assertEquals(server.validAccess, tokens.tokens?.accessToken)
        assertEquals(server.validRefresh, tokens.tokens?.refreshToken)
        val meCalls = server.requestsTo("/api/v1/me")
        assertEquals(listOf("Bearer expired", "Bearer ${server.validAccess}"), meCalls.map { it.headers[HttpHeaders.Authorization] })
    }

    @Test fun `concurrent 401s share one refresh`() = runTest {
        signedIn(access = "expired")
        // Real threads: the point is genuine concurrency.
        val s = session(Dispatchers.IO)
        val callers = 5
        // Hold the refresh until every caller has seen its 401, so they genuinely overlap.
        val gate = CompletableDeferred<Unit>()
        server.refreshGate = gate
        server.onUnauthorized = { if (server.unauthorizedCount.get() == callers) gate.complete(Unit) }

        val results = (1..callers).map { async(Dispatchers.Default) { s.me() } }.awaitAll()

        assertTrue(results.all { it == ApiResult.Success(alice) })
        assertEquals("a refresh token is spent exactly once", 1, server.refreshCalls.get())
        assertEquals(1, tokens.writes.get())
    }

    @Test fun `a refused refresh clears the tokens and signs out with a notice`() = runTest {
        signedIn(access = "expired")
        server.refreshRejected = true
        val s = session(UnconfinedTestDispatcher(testScheduler))

        assertEquals(ApiResult.Failure(ApiError.SignedOut), s.me())

        assertNull(tokens.tokens)
        assertNull(prefs.account)
        assertEquals(AccountState.SignedOut(serverUrl, SignedOutNotice.SessionEnded), s.state.value)
        assertEquals("the server is remembered for signing in again", serverUrl.value, prefs.serverUrl)
    }

    @Test fun `a refreshed pair that cannot be stored ends the session`() = runTest {
        signedIn(access = "expired")
        val s = session(UnconfinedTestDispatcher(testScheduler))
        tokens.failWrites = true

        assertEquals(ApiResult.Failure(ApiError.SignedOut), s.me())

        assertNull(tokens.tokens)
        assertEquals(AccountState.SignedOut(serverUrl, SignedOutNotice.SessionEnded), s.state.value)
    }

    @Test fun `a refresh that cannot reach the server keeps the session`() = runTest {
        signedIn(access = "expired")
        server.refreshOffline = true
        val s = session(UnconfinedTestDispatcher(testScheduler))

        assertEquals(ApiResult.Failure(ApiError.Network), s.me())

        assertEquals("refresh-1", tokens.tokens?.refreshToken)
        assertTrue(s.state.value is AccountState.SignedIn)
    }

    @Test fun `with no session an authorized call fails without a request`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        assertEquals(ApiResult.Failure(ApiError.SignedOut), s.me())
        assertTrue(server.requests.isEmpty())
    }

    @Test fun `an authorized call to another host is refused before anything is sent`() = runTest {
        signedIn()
        val s = session(UnconfinedTestDispatcher(testScheduler))
        try {
            s.authorized(HttpMethod.Get, "api/v1/me", configure = { url(Url("https://elsewhere.example.com/steal")) }) { }
            fail("expected the request to be refused")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(server.requests.isEmpty())
    }

    @Test fun `an error status reaches the caller with the server's code`() = runTest {
        signedIn()
        val s = session(UnconfinedTestDispatcher(testScheduler))
        val result = s.authorized(HttpMethod.Get, "api/v1/nothing-here") { }
        assertEquals(ApiResult.Failure(ApiError.Http(404, "not_found")), result)
    }

    @Test fun `an untrusted certificate is reported as such`() = runTest {
        val engine = MockEngine { throw SSLHandshakeException("unknown CA") }
        val s = ServerSession(tokens, prefs, engine, REDIRECT, UnconfinedTestDispatcher(testScheduler))
        assertEquals(ApiResult.Failure(ApiError.Certificate), s.authMethods(serverUrl))
    }

    @Test fun `a web page where the API should be is not a Trailog server`() = runTest {
        val engine = MockEngine {
            respond("<html>login</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
        }
        val s = ServerSession(tokens, prefs, engine, REDIRECT, UnconfinedTestDispatcher(testScheduler))
        assertEquals(ApiResult.Failure(ApiError.NotTrailog), s.authMethods(serverUrl))
    }

    // ---- sign-out ----

    @Test fun `sign-out retires the refresh token on the server and forgets it locally`() = runTest {
        signedIn()
        val s = session(UnconfinedTestDispatcher(testScheduler))

        s.signOut()

        assertNull(tokens.tokens)
        assertNull(prefs.account)
        assertEquals(AccountState.SignedOut(serverUrl), s.state.value)
        val logout = server.requestsTo("/api/v1/auth/logout").single()
        assertEquals("refresh-1", FakeServer.body(logout)["refreshToken"]?.jsonPrimitive?.content)
    }

    @Test fun `sign-out works offline`() = runTest {
        signedIn()
        server.offline = true
        val s = session(UnconfinedTestDispatcher(testScheduler))

        s.signOut()

        assertNull(tokens.tokens)
        assertTrue(s.state.value is AccountState.SignedOut)
    }

    // ---- browser sign-in ----

    @Test fun `the browser is sent to the server's own start route with an S256 challenge`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))

        val url = Url(s.beginBrowserSignIn(serverUrl)!!)

        assertEquals("trailog.example.org", url.host)
        assertEquals("/api/v1/auth/oidc/start", url.encodedPath)
        val pending = tokens.pending
        assertNotNull(pending)
        pending!!
        assertEquals("mobile", url.parameters["clientType"])
        assertEquals(REDIRECT, url.parameters["redirectUri"])
        assertEquals("S256", url.parameters["codeChallengeMethod"])
        assertEquals(s256(pending.verifier), url.parameters["codeChallenge"])
        assertEquals(pending.state, url.parameters["state"])
        assertTrue(Regex("^[A-Za-z0-9_-]{43}$").matches(pending.verifier))
        assertEquals(AccountState.AwaitingBrowser(serverUrl), s.state.value)
    }

    @Test fun `the redirect with the right state is exchanged with the verifier`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        s.beginBrowserSignIn(serverUrl)
        val pending = tokens.pending!!
        server.boundVerifier = pending.verifier

        val result = s.completeBrowserSignIn("$REDIRECT?code=${server.loginCode}&state=${pending.state}")

        assertEquals(ApiResult.Success(alice), result)
        assertEquals(AccountState.SignedIn(serverUrl, alice), s.state.value)
        assertNull("the verifier is single-use", tokens.pending)
        assertNotNull(tokens.tokens)
    }

    @Test fun `a redirect with another state is ignored and the sign-in stays open`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        s.beginBrowserSignIn(serverUrl)

        assertNull(s.completeBrowserSignIn("$REDIRECT?code=forged&state=not-ours"))

        assertNotNull(tokens.pending)
        assertTrue(server.requestsTo("/api/v1/auth/oidc/exchange").isEmpty())
        assertEquals(AccountState.AwaitingBrowser(serverUrl), s.state.value)
    }

    @Test fun `a redirect with no sign-in in progress is ignored`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        assertNull(s.completeBrowserSignIn("$REDIRECT?code=x&state=y"))
        assertTrue(server.requests.isEmpty())
    }

    @Test fun `an error redirect signs out with the reason`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        s.beginBrowserSignIn(serverUrl)
        val state = tokens.pending!!.state

        s.completeBrowserSignIn("$REDIRECT?error=not_in_group&state=$state")

        assertEquals(
            AccountState.SignedOut(serverUrl, SignedOutNotice.BrowserSignInFailed(ApiError.BrowserSignIn("not_in_group"))),
            s.state.value,
        )
        assertNull(tokens.pending)
    }

    @Test fun `a sign-in finished after ten minutes is refused`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        s.beginBrowserSignIn(serverUrl)
        val state = tokens.pending!!.state
        now += ServerSession.PENDING_LIFETIME_MS + 1

        val result = s.completeBrowserSignIn("$REDIRECT?code=${server.loginCode}&state=$state")

        assertEquals(ApiResult.Failure(ApiError.BrowserSignIn(ServerSession.EXPIRED)), result)
        assertTrue(server.requestsTo("/api/v1/auth/oidc/exchange").isEmpty())
    }

    @Test fun `a wrong verifier fails the exchange`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        s.beginBrowserSignIn(serverUrl)
        server.boundVerifier = "someone-elses-verifier"

        val result = s.completeBrowserSignIn("$REDIRECT?code=${server.loginCode}&state=${tokens.pending!!.state}")

        assertEquals(ApiResult.Failure(ApiError.Http(400, "invalid_grant")), result)
        assertNull(tokens.tokens)
        assertTrue(s.state.value is AccountState.SignedOut)
    }

    @Test fun `a pending sign-in survives process death`() = runTest {
        session(UnconfinedTestDispatcher(testScheduler)).beginBrowserSignIn(serverUrl)
        // A new session over the same storage is what a restarted process sees.
        val restarted = session(UnconfinedTestDispatcher(testScheduler))
        assertEquals(AccountState.AwaitingBrowser(serverUrl), restarted.state.value)
    }

    @Test fun `a verifier that cannot be stored stops the browser sign-in before it starts`() = runTest {
        tokens.failWrites = true
        val s = session(UnconfinedTestDispatcher(testScheduler))
        assertNull(s.beginBrowserSignIn(serverUrl))
        assertEquals(
            AccountState.SignedOut(serverUrl, SignedOutNotice.BrowserSignInFailed(ApiError.Storage)),
            s.state.value,
        )
    }

    @Test fun `cancelling forgets the verifier`() = runTest {
        val s = session(UnconfinedTestDispatcher(testScheduler))
        s.beginBrowserSignIn(serverUrl)
        s.cancelBrowserSignIn()
        assertNull(tokens.pending)
        assertEquals(AccountState.SignedOut(serverUrl), s.state.value)
    }

    @Test fun `redirect uris differ per build type`() {
        assertEquals("io.github.martinzitka.trailog:/oauth2redirect", ServerSession.redirectUriFor("io.github.martinzitka.trailog"))
        assertEquals(
            "io.github.martinzitka.trailog.debug:/oauth2redirect",
            ServerSession.redirectUriFor("io.github.martinzitka.trailog.debug"),
        )
    }

    @Test fun `tokens never appear in toString`() {
        assertTrue("secret" !in TokenPair("secret", "secret").toString())
        assertTrue("secret" !in PendingBrowserSignIn("s", "secret", "secret", 0).toString())
    }

    private fun s256(verifier: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

    private companion object {
        const val REDIRECT = "io.github.martinzitka.trailog.debug:/oauth2redirect"
    }
}
