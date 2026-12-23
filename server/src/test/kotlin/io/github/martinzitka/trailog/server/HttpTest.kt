package io.github.martinzitka.trailog.server

import io.github.martinzitka.trailog.server.support.testConfig
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HttpTest {
    @Test
    fun `health reports ok with the database up`() = withServer {
        val response = client.get("/health")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"status":"ok"}""", response.bodyAsText())
    }

    @Test
    fun `security headers are on every response`() = withServer {
        val response = client.get("/health")
        assertEquals("nosniff", response.headers["X-Content-Type-Options"])
        assertEquals("no-referrer", response.headers["Referrer-Policy"])
        assertTrue(response.headers[HttpHeaders.StrictTransportSecurity]!!.startsWith("max-age="))
        assertTrue("frame-ancestors 'none'" in response.headers["Content-Security-Policy"]!!)
    }

    @Test
    fun `unknown paths are 404`() = withServer {
        assertEquals(HttpStatusCode.NotFound, client.get("/nope").status)
    }

    @Test
    fun `an allowlisted origin gets CORS headers`() =
        withServer(testConfig(corsOrigins = listOf("https://trailog.example"))) {
            val response = client.get("/health") { header(HttpHeaders.Origin, "https://trailog.example") }
            assertEquals("https://trailog.example", response.headers[HttpHeaders.AccessControlAllowOrigin])
        }

    @Test
    fun `any other origin is refused`() =
        withServer(testConfig(corsOrigins = listOf("https://trailog.example"))) {
            val response = client.options("/health") {
                header(HttpHeaders.Origin, "https://evil.example")
                header(HttpHeaders.AccessControlRequestMethod, "GET")
            }
            assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
        }

    @Test
    fun `with no allowlist no origin is allowed`() = withServer {
        val response = client.get("/health") { header(HttpHeaders.Origin, "https://trailog.example") }
        assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
    }
}
