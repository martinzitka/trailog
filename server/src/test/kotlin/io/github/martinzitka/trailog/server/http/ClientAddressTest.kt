package io.github.martinzitka.trailog.server.http

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientAddressTest {
    private val proxy = "192.0.2.1"
    private val trusted = TrustedProxies.parse("192.0.2.1, 198.51.100.0/24, 2001:db8:1::/48")

    private fun resolve(peer: String, vararg header: String, proxies: TrustedProxies = trusted) =
        resolveClientAddress(peer, header.toList(), proxies)

    @Test
    fun `with no trusted proxies the header is ignored`() {
        assertEquals(proxy, resolve(proxy, "203.0.113.7", proxies = TrustedProxies.NONE))
        assertEquals(proxy, resolve(proxy, "203.0.113.7", proxies = TrustedProxies.parse("")))
        assertEquals(proxy, resolve(proxy, "203.0.113.7", proxies = TrustedProxies.parse(null)))
    }

    @Test
    fun `an untrusted peer cannot choose its address with a spoofed header`() {
        assertEquals("203.0.113.9", resolve("203.0.113.9", "192.0.2.77"))
        assertEquals("203.0.113.9", resolve("203.0.113.9", "192.0.2.77, 203.0.113.50"))
    }

    @Test
    fun `a trusted peer's header names the client`() {
        assertEquals("203.0.113.7", resolve(proxy, "203.0.113.7"))
    }

    @Test
    fun `without a header the client is the trusted peer itself`() {
        assertEquals(proxy, resolve(proxy))
        assertEquals(proxy, resolve(proxy, ""))
    }

    @Test
    fun `the header is read from the right, so a client's own entries are ignored`() {
        // The client sent "X-Forwarded-For: 10.0.0.1"; the proxy appended what it really saw.
        assertEquals("203.0.113.7", resolve(proxy, "10.0.0.1, 203.0.113.7"))
        // Nor can it hide behind a trusted address it claims for itself.
        assertEquals("203.0.113.7", resolve(proxy, "198.51.100.5, 203.0.113.7"))
    }

    @Test
    fun `a chain of trusted proxies is skipped`() {
        assertEquals("203.0.113.7", resolve(proxy, "10.0.0.1, 203.0.113.7, 198.51.100.20, 198.51.100.21"))
        // Several header lines are one list, in order.
        assertEquals("203.0.113.7", resolve(proxy, "10.0.0.1, 203.0.113.7", "198.51.100.20"))
    }

    @Test
    fun `when every entry is trusted the leftmost is the client`() {
        assertEquals("198.51.100.20", resolve(proxy, "198.51.100.20, 198.51.100.21"))
    }

    @Test
    fun `padding the header cannot push the answer back to the proxy`() {
        val padding = List(100) { "198.51.100.${it % 250 + 1}" }.joinToString()
        assertEquals("203.0.113.7", resolve(proxy, "$padding, 203.0.113.7"))
        // A garbage prefix beyond the client is never reached.
        assertEquals("203.0.113.7", resolve(proxy, "not-an-ip, <script>, 203.0.113.7"))
    }

    @Test
    fun `a malformed header falls back to the peer`() {
        for (garbage in listOf("unknown", "203.0.113", "203.0.113.256", "example.org", "1.2.3.4:80", "0x7f.0.0.1", " , ")) {
            assertEquals(proxy, resolve(proxy, garbage), garbage)
        }
    }

    @Test
    fun `ipv6 peers, entries and ranges`() {
        assertEquals("2001:db8:2:0:0:0:0:5", resolve("2001:db8:1::10", "2001:db8:2::5"))
        assertEquals("203.0.113.7", resolve("2001:db8:1:ffff::1", "203.0.113.7"))
        assertEquals("2001:db8:1:0:0:0:0:10", resolve("2001:db8:1::10"))
        // Outside the /48: not trusted.
        assertEquals("2001:db8:2:0:0:0:0:10", resolve("2001:db8:2::10", "203.0.113.7"))
        // A zone on the peer, as a socket may report it, is dropped.
        assertEquals("203.0.113.7", resolve("2001:db8:1::10%eth0", "203.0.113.7"))
    }

    @Test
    fun `one client is one key however its address is written`() {
        assertEquals(resolve(proxy, "2001:DB8:2:0::5"), resolve(proxy, "2001:db8:2::5"))
        // An IPv4-mapped IPv6 peer is the IPv4 address, and as such trusted.
        assertEquals("203.0.113.7", resolve("::ffff:192.0.2.1", "203.0.113.7"))
    }

    @Test
    fun `a peer that is not an address is used as it is`() {
        assertEquals("localhost", resolve("localhost", "203.0.113.7"))
    }

    @Test
    fun `cidr membership`() {
        val proxies = TrustedProxies.parse("10.0.0.0/8, 172.16.0.0/12, 2001:db8::/32, 192.0.2.128/25")
        for (inside in listOf("10.255.1.2", "172.31.255.255", "2001:db8:ffff::1", "192.0.2.200")) {
            assertTrue(proxies.isTrusted(IpLiteral.parse(inside)!!), inside)
        }
        for (outside in listOf("11.0.0.1", "172.32.0.1", "2001:db9::1", "192.0.2.127", "::1")) {
            assertFalse(proxies.isTrusted(IpLiteral.parse(outside)!!), outside)
        }
    }

    @Test
    fun `the setting rejects bad entries by name`() {
        val bad = listOf(
            "proxy.example.org", "192.0.2.1/33", "2001:db8::/129", "192.0.2.0/", "192.0.2.1/24",
            "0.0.0.0/0", "::/0", "192.0.2", "fe80::1%eth0", "*", "192.0.2.1/-1",
        )
        for (entry in bad) {
            val e = assertFailsWith<IllegalArgumentException>(entry) { TrustedProxies.parse("192.0.2.1, $entry") }
            assertTrue("TRAILOG_TRUSTED_PROXIES" in e.message!!, e.message)
            assertTrue(entry in e.message!!, e.message)
        }
    }

    @Test
    fun `literals are parsed without a lookup`() {
        assertNull(IpLiteral.parse("localhost"))
        assertNull(IpLiteral.parse("example.org"))
        assertNull(IpLiteral.parse("1.2.3"))
        assertNull(IpLiteral.parse("01.2.3.4"))
        assertNull(IpLiteral.parse("2001:db8::1::2"))
        assertNull(IpLiteral.parse(""))
        assertEquals("192.0.2.1", IpLiteral.parse("192.0.2.1")!!.hostAddress)
    }
}
