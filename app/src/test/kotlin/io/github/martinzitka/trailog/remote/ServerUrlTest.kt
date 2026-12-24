package io.github.martinzitka.trailog.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlTest {

    private fun valid(input: String) = (ServerUrl.parse(input) as ServerUrl.Parsed.Valid).url.value

    private fun problem(input: String) = (ServerUrl.parse(input) as ServerUrl.Parsed.Invalid).problem

    @Test fun `https addresses are normalised`() {
        assertEquals("https://trailog.example.org", valid("https://trailog.example.org"))
        assertEquals("https://trailog.example.org", valid("  HTTPS://Trailog.Example.org/  "))
        assertEquals("https://example.org/trailog", valid("https://example.org/trailog/"))
        assertEquals("https://example.org:8443", valid("https://example.org:8443"))
        assertEquals("https://example.org", valid("https://example.org:443"))
    }

    @Test fun `a bare host is taken as https`() {
        assertEquals("https://trailog.example.org", valid("trailog.example.org"))
    }

    @Test fun `plain http is refused, not upgraded`() {
        assertEquals(ServerUrl.Problem.NOT_HTTPS, problem("http://trailog.example.org"))
    }

    @Test fun `nothing entered`() {
        assertEquals(ServerUrl.Problem.EMPTY, problem("   "))
    }

    @Test fun `other schemes, user info, queries and fragments are refused`() {
        assertEquals(ServerUrl.Problem.MALFORMED, problem("ftp://example.org"))
        assertEquals(ServerUrl.Problem.MALFORMED, problem("https://user:pw@example.org"))
        assertEquals(ServerUrl.Problem.MALFORMED, problem("https://example.org/?x=1"))
        assertEquals(ServerUrl.Problem.MALFORMED, problem("https://example.org/#top"))
        assertEquals(ServerUrl.Problem.MALFORMED, problem("https://"))
        assertEquals(ServerUrl.Problem.MALFORMED, problem("not a url"))
    }

    @Test fun `same origin compares scheme, host and port`() {
        val url = (ServerUrl.parse("https://example.org/trailog") as ServerUrl.Parsed.Valid).url
        assertTrue(url.sameOrigin("https", "EXAMPLE.org", 443))
        assertFalse(url.sameOrigin("http", "example.org", 443))
        assertFalse(url.sameOrigin("https", "example.org", 8443))
        assertFalse(url.sameOrigin("https", "evil.example", 443))
    }

    @Test fun `endpoints keep the server's path`() {
        val url = (ServerUrl.parse("https://example.org/trailog") as ServerUrl.Parsed.Valid).url
        assertEquals("https://example.org/trailog/api/v1/me", ServerSession.endpoint(url, "api/v1/me").toString())
    }
}
