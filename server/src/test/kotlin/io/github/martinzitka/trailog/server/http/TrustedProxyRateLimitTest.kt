package io.github.martinzitka.trailog.server.http

import io.github.martinzitka.trailog.server.auth.AuthLimits
import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.support.TEST_UA
import io.github.martinzitka.trailog.server.support.TestDatabase
import io.github.martinzitka.trailog.server.support.testConfig
import io.github.martinzitka.trailog.server.trailog
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.assertEquals

/**
 * The auth rate limiter behind a reverse proxy (ADR 0037), over a real socket: the test engine has
 * no peer address, and the peer address is the whole point. The test client connects from
 * loopback, so loopback plays the proxy.
 */
class TrustedProxyRateLimitTest {
    private val http = HttpClient.newHttpClient()

    private fun withNetty(trustedProxies: String, block: (port: Int) -> Unit) {
        val config = testConfig().copy(trustedProxies = TrustedProxies.parse(trustedProxies))
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            trailog(config, TestDatabase.dataSource)
        }.start(wait = false)
        try {
            block(runBlocking { server.engine.resolvedConnectors() }.first().port)
        } finally {
            server.stop(gracePeriodMillis = 0, timeoutMillis = 1000)
        }
    }

    /** A refresh with a token nobody holds: 401 while under the limit, 429 over it. */
    private fun refresh(port: Int, forwardedFor: String?): Int {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/auth/refresh"))
            .header("Content-Type", "application/json")
            .header("User-Agent", TEST_UA)
            .apply { if (forwardedFor != null) header("X-Forwarded-For", forwardedFor) }
            .POST(HttpRequest.BodyPublishers.ofString("""{"refreshToken":"${Secrets.token()}"}"""))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    @Test
    fun `clients behind a trusted proxy get a bucket each`() = withNetty("127.0.0.1, ::1") { port ->
        val one = (1..AuthLimits.RATE_LIMIT_REQUESTS + 1).map { refresh(port, "203.0.113.1") }
        assertEquals(List(AuthLimits.RATE_LIMIT_REQUESTS) { 401 } + 429, one)
        // The first client is locked out; the second, through the same proxy, is not.
        assertEquals(401, refresh(port, "203.0.113.2"))
        // A client cannot escape its bucket by claiming more hops: only the proxy's entry counts.
        assertEquals(429, refresh(port, "203.0.113.99, 203.0.113.1"))
    }

    @Test
    fun `a direct client cannot leave its bucket with a forged header`() = withNetty("192.0.2.1") { port ->
        val statuses = (1..AuthLimits.RATE_LIMIT_REQUESTS + 1).map { refresh(port, "203.0.113.$it") }
        assertEquals(List(AuthLimits.RATE_LIMIT_REQUESTS) { 401 } + 429, statuses)
        assertEquals(429, refresh(port, null))
    }

    @Test
    fun `with no trusted proxies everything behind one address shares a bucket`() = withNetty("") { port ->
        val statuses = (1..AuthLimits.RATE_LIMIT_REQUESTS + 1).map { refresh(port, "203.0.113.$it") }
        assertEquals(429, statuses.last())
    }
}
