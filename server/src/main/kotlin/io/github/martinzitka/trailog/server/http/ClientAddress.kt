package io.github.martinzitka.trailog.server.http

import io.ktor.server.application.ApplicationCall
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * The reverse proxies whose `X-Forwarded-For` the server believes (ADR 0037): IP addresses and
 * CIDR ranges, IPv4 and IPv6. Empty, the default, trusts nothing, and the client's address is
 * the connection's.
 */
class TrustedProxies private constructor(private val ranges: List<IpRange>) {
    val isEmpty: Boolean get() = ranges.isEmpty()

    fun isTrusted(address: InetAddress): Boolean = ranges.any { it.contains(address) }

    override fun toString(): String = ranges.joinToString(prefix = "TrustedProxies(", postfix = ")")

    companion object {
        val NONE = TrustedProxies(emptyList())

        /**
         * Parses `TRAILOG_TRUSTED_PROXIES`: comma-separated addresses and CIDR ranges. A bad entry is
         * an [IllegalArgumentException] naming it, so a typo stops the server instead of silently
         * trusting less (or more) than intended.
         */
        fun parse(value: String?): TrustedProxies {
            val entries = value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            return TrustedProxies(entries.map(::parseRange))
        }

        private fun parseRange(entry: String): IpRange {
            fun bad(why: String): Nothing =
                throw IllegalArgumentException("$ENV: $why: $entry")
            val address = IpLiteral.parse(entry.substringBefore('/'), allowZone = false)
                ?: bad("not an IP address or CIDR range")
            val bits = address.address.size * 8
            val prefix = if ('/' in entry) {
                entry.substringAfter('/').takeIf { it.matches(Regex("^[0-9]{1,3}$")) }?.toInt()
                    ?.takeIf { it in 0..bits }
                    ?: bad("not an IP address or CIDR range")
            } else {
                bits
            }
            if (prefix == 0) bad("a /0 range would trust every address, which lets any client choose its own")
            val range = IpRange(address, prefix)
            if (!range.isNetworkAddress()) bad("the range has host bits set; write its network address")
            return range
        }

        private const val ENV = "TRAILOG_TRUSTED_PROXIES"
    }
}

/** A CIDR range. [address] is the network address; a single address is a full-length prefix. */
internal class IpRange(private val address: InetAddress, private val prefix: Int) {
    private val network = address.address

    fun contains(candidate: InetAddress): Boolean {
        val bytes = candidate.address
        if (bytes.size != network.size) return false
        return matches(bytes)
    }

    fun isNetworkAddress(): Boolean {
        val masked = network.copyOf()
        for (i in masked.indices) masked[i] = (masked[i].toInt() and mask(i)).toByte()
        return masked.contentEquals(network)
    }

    private fun matches(bytes: ByteArray): Boolean =
        bytes.indices.all { i -> (bytes[i].toInt() and mask(i)) == (network[i].toInt() and mask(i)) }

    /** The prefix mask for byte [index], as an int 0..255. */
    private fun mask(index: Int): Int {
        val bits = (prefix - index * 8).coerceIn(0, 8)
        return (0xFF shl (8 - bits)) and 0xFF
    }

    override fun toString(): String = "${address.hostAddress}/$prefix"
}

/**
 * IP address literals, parsed without ever touching DNS. `InetAddress.getByName` resolves
 * anything that is not a literal, which would turn a header value into a lookup.
 */
internal object IpLiteral {
    private val IPV4 = Regex("^(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}$")
    private val IPV6_CHARS = Regex("^[0-9A-Fa-f:.]{2,45}$")

    /**
     * The address [text] spells, or null if it is not an IPv4 or IPv6 literal. An IPv4-mapped IPv6
     * address comes back as its IPv4 address, so one client is one key whichever way a socket
     * reports it. A zone suffix (`%eth0`) is dropped when [allowZone], and refused otherwise.
     */
    fun parse(text: String, allowZone: Boolean = true): InetAddress? {
        if (IPV4.matches(text)) {
            val bytes = text.split('.').map { it.toInt().toByte() }.toByteArray()
            return InetAddress.getByAddress(bytes)
        }
        val unzoned = if ('%' in text) {
            if (!allowZone) return null
            text.substringBefore('%')
        } else {
            text
        }
        // A literal with a colon is parsed as IPv6 and refused if malformed; it is never looked up.
        if (':' !in unzoned || !IPV6_CHARS.matches(unzoned)) return null
        val address = runCatching { InetAddress.getByName(unzoned) }.getOrNull() ?: return null
        return when (address) {
            is Inet4Address -> InetAddress.getByAddress(address.address)
            is Inet6Address -> InetAddress.getByAddress(address.address)
            else -> null
        }
    }
}

/**
 * The client's address, as a canonical string, for a request that arrived from [peer] carrying the
 * `X-Forwarded-For` values [forwardedFor] (each header line as received, in order).
 *
 * The header is believed only when [peer] is a trusted proxy. It is then read from the right,
 * because each proxy appends the address it saw and only the rightmost entries were written by
 * proxies we trust; anything further left could have been sent by the client. Entries that are
 * themselves trusted proxies are skipped and the first untrusted one is the client. If every entry
 * read is trusted, the leftmost of them is. A missing or malformed header falls back to the peer,
 * and a peer that is not an IP literal is returned as it is.
 */
fun resolveClientAddress(peer: String, forwardedFor: List<String>, trusted: TrustedProxies): String {
    val peerAddress = IpLiteral.parse(peer) ?: return peer
    if (trusted.isEmpty || !trusted.isTrusted(peerAddress) || forwardedFor.isEmpty()) {
        return peerAddress.hostAddress
    }
    val hops = forwardedFor.flatMap { it.split(',') }.map { it.trim() }
    var leftmostTrusted: InetAddress? = null
    // Only the rightmost hops are read: a client can pad the left of the header with anything, and
    // must not be able to push the answer back to the proxy's address, the bucket everyone shares.
    for (hop in hops.asReversed().take(MAX_FORWARDED_HOPS)) {
        val address = IpLiteral.parse(hop) ?: return peerAddress.hostAddress
        if (!trusted.isTrusted(address)) return address.hostAddress
        leftmostTrusted = address
    }
    return (leftmostTrusted ?: peerAddress).hostAddress
}

/** More trusted proxies in a row than any real chain has. */
private const val MAX_FORWARDED_HOPS = 32

/** The client address of this call (see [resolveClientAddress]); the connection's peer by default. */
fun ApplicationCall.clientAddress(trusted: TrustedProxies): String =
    resolveClientAddress(
        peer = request.local.remoteAddress,
        forwardedFor = request.headers.getAll("X-Forwarded-For").orEmpty(),
        trusted = trusted,
    )
