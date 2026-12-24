package io.github.martinzitka.trailog.remote

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * An in-memory Trailog server for the client tests, on Ktor's [MockEngine]: the auth routes of
 * ADR 0029/0030 with token rotation, and one authenticated route, `GET /api/v1/me`.
 *
 * Each knob below changes one behaviour, so a test states exactly the server it needs.
 */
class FakeServer(val base: String = "https://trailog.example.org") {

    /** The access token the server currently accepts; anything else gets 401. */
    @Volatile var validAccess = "access-1"

    /** The refresh token the server currently accepts. */
    @Volatile var validRefresh = "refresh-1"

    private val issued = AtomicInteger(1)

    var password = "correct horse battery"
    var methods = """{"password":true,"oidc":{"displayName":"Authentik"}}"""
    var account = """{"id":"u1","username":"alice","displayName":"Alice","role":"user"}"""

    /** The login code the identity-provider flow hands out, and the verifier it was bound to. */
    var loginCode = "login-code"
    var boundVerifier: String? = null

    /** Refresh answers 401, as after reuse detection, revocation or expiry. */
    @Volatile var refreshRejected = false

    /** Refresh fails at the transport level, as with no signal. */
    @Volatile var refreshOffline = false

    /** Completes before refresh answers, so a test can hold a refresh in flight. */
    @Volatile var refreshGate: CompletableDeferred<Unit>? = null

    /** Every endpoint fails at the transport level. */
    @Volatile var offline = false

    /** Every request, in order, for assertions. */
    val requests: MutableList<HttpRequestData> = Collections.synchronizedList(mutableListOf())

    val refreshCalls = AtomicInteger(0)
    val unauthorizedCount = AtomicInteger(0)

    /** Called with each 401 the server sends to an authenticated route. */
    @Volatile var onUnauthorized: (() -> Unit)? = null

    /**
     * More authenticated routes, e.g. the sync API (FakeSyncServer). Reached only with the current
     * access token, like `/me`; answers null for a path it does not serve.
     */
    @Volatile var routes: (suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData?)? = null

    val engine = MockEngine { request -> handle(request) }

    fun requestsTo(path: String) = synchronized(requests) { requests.filter { it.url.encodedPath == path } }

    private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
        requests += request
        if (offline) throw IOException("offline")
        val path = request.url.encodedPath
        return when (path) {
            "/api/v1/auth/methods" -> json(methods)
            "/api/v1/auth/login" -> {
                val body = body(request)
                if (body["password"]?.jsonPrimitive?.content == password) tokens() else error(401, "invalid_credentials")
            }
            "/api/v1/auth/oidc/exchange" -> {
                val body = body(request)
                val ok = body["code"]?.jsonPrimitive?.content == loginCode &&
                    body["codeVerifier"]?.jsonPrimitive?.content == boundVerifier
                if (ok) tokens() else error(400, "invalid_grant")
            }
            "/api/v1/auth/refresh" -> {
                refreshCalls.incrementAndGet()
                refreshGate?.await()
                if (refreshOffline) throw IOException("offline")
                val presented = body(request)["refreshToken"]?.jsonPrimitive?.content
                if (refreshRejected || presented != validRefresh) error(401, "invalid_token") else tokens()
            }
            "/api/v1/auth/logout" -> respond("", HttpStatusCode.NoContent)
            "/api/v1/me" -> {
                if (request.headers[HttpHeaders.Authorization] != "Bearer $validAccess") {
                    unauthorizedCount.incrementAndGet()
                    onUnauthorized?.invoke()
                    error(401, "unauthorized")
                } else {
                    json(account)
                }
            }
            else -> {
                val extra = routes ?: return error(404, "not_found")
                if (request.headers[HttpHeaders.Authorization] != "Bearer $validAccess") {
                    unauthorizedCount.incrementAndGet()
                    onUnauthorized?.invoke()
                    error(401, "unauthorized")
                } else {
                    extra(request) ?: error(404, "not_found")
                }
            }
        }
    }

    /** Rotates: issues a new pair and stops accepting the old one, as the real server does. */
    private fun MockRequestHandleScope.tokens(): HttpResponseData {
        val n = issued.incrementAndGet()
        validAccess = "access-$n"
        validRefresh = "refresh-$n"
        return json("""{"accessToken":"$validAccess","refreshToken":"$validRefresh","expiresIn":900}""")
    }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.error(status: Int, code: String) =
        json("""{"error":"$code"}""", HttpStatusCode.fromValue(status))

    companion object {
        fun body(request: HttpRequestData): JsonObject {
            val bytes = (request.body as OutgoingContent.ByteArrayContent).bytes()
            return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        }
    }
}

class FakeTokenStore(
    @Volatile var tokens: TokenPair? = null,
    @Volatile var pending: PendingBrowserSignIn? = null,
) : TokenStore {
    val writes = AtomicInteger(0)

    /** Every write fails, as when the Keystore refuses. */
    @Volatile var failWrites = false

    override fun readTokens() = tokens
    override fun writeTokens(tokens: TokenPair): Boolean {
        if (failWrites) return false
        writes.incrementAndGet()
        this.tokens = tokens
        return true
    }
    override fun clearTokens() {
        tokens = null
    }
    override fun readPendingSignIn() = pending
    override fun writePendingSignIn(pending: PendingBrowserSignIn): Boolean {
        if (failWrites) return false
        this.pending = pending
        return true
    }
    override fun clearPendingSignIn() {
        pending = null
    }
}

class FakeAccountPrefs(
    @Volatile override var serverUrl: String? = null,
    @Volatile override var account: Account? = null,
) : AccountPrefs
