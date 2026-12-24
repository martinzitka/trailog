package io.github.martinzitka.trailog.server.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Random secrets and their stored digests: refresh tokens, invite codes, throttle keys. */
object Secrets {
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    /** [bytes] random bytes, base64url without padding. */
    fun token(bytes: Int = 32): String = encoder.encodeToString(ByteArray(bytes).also(random::nextBytes))

    fun sha256(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
}
