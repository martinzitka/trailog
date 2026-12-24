package io.github.martinzitka.trailog.remote

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * PKCE (RFC 7636, S256) and the OAuth `state` for the browser sign-in (ADR 0030, ADR 0033).
 *
 * The verifier is 32 random bytes, base64url without padding: 43 characters, the minimum RFC 7636
 * allows and exactly what the server's `[A-Za-z0-9._~-]{43,128}` accepts. The challenge is the
 * base64url SHA-256 of the verifier, 43 characters. The state is 16 random bytes, enough that a
 * forged redirect cannot guess it.
 */
internal class Pkce(private val random: SecureRandom = SecureRandom()) {

    fun verifier(): String = randomToken(VERIFIER_BYTES)

    fun state(): String = randomToken(STATE_BYTES)

    private fun randomToken(bytes: Int): String =
        encoder.encodeToString(ByteArray(bytes).also(random::nextBytes))

    companion object {
        private const val VERIFIER_BYTES = 32
        private const val STATE_BYTES = 16
        private val encoder = Base64.getUrlEncoder().withoutPadding()

        fun challenge(verifier: String): String =
            encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        /** Constant-time comparison, so a forged redirect learns nothing from timing. */
        fun matches(expected: String, actual: String?): Boolean =
            actual != null && MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray())
    }
}
