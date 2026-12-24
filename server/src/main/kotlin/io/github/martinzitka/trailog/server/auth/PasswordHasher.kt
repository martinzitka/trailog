package io.github.martinzitka.trailog.server.auth

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Argon2id password hashing (ADR 0029), stored as a PHC string:
 * `$argon2id$v=19$m=19456,t=2,p=1$<salt>$<hash>`.
 *
 * Verification reads the parameters from the stored string, so raising [Params] later leaves
 * old hashes verifiable; [needsRehash] tells the sign-in path to upgrade them.
 */
class PasswordHasher(
    private val params: Params = Params.OWASP,
    private val random: SecureRandom = SecureRandom(),
) {
    /** Memory in KiB, iterations, parallelism. */
    data class Params(val memory: Int, val iterations: Int, val parallelism: Int) {
        companion object {
            /** OWASP Password Storage Cheat Sheet, first Argon2id configuration. */
            val OWASP = Params(memory = 19_456, iterations = 2, parallelism = 1)
        }
    }

    fun hash(password: String): String {
        val salt = ByteArray(SALT_LENGTH).also(random::nextBytes)
        val hash = derive(password, salt, params, HASH_LENGTH)
        return "\$argon2id\$v=19\$m=${params.memory},t=${params.iterations},p=${params.parallelism}" +
            "\$${b64(salt)}\$${b64(hash)}"
    }

    /** Constant-time comparison. A malformed stored string verifies as false, never throws. */
    fun verify(password: String, stored: String): Boolean {
        val parsed = parse(stored) ?: return false
        val candidate = derive(password, parsed.salt, parsed.params, parsed.hash.size)
        return MessageDigest.isEqual(candidate, parsed.hash)
    }

    fun needsRehash(stored: String): Boolean = parse(stored)?.params != params

    /**
     * Spends the same work as a real verification and returns false. Called when the username is
     * unknown, so response timing does not reveal which accounts exist.
     */
    fun verifyDummy(password: String): Boolean {
        verify(password, dummy)
        return false
    }

    private val dummy: String by lazy { hash("dummy-password-for-timing") }

    private class Parsed(val params: Params, val salt: ByteArray, val hash: ByteArray)

    private fun parse(stored: String): Parsed? {
        val parts = stored.split('$')
        // ["", "argon2id", "v=19", "m=..,t=..,p=..", salt, hash]
        if (parts.size != 6 || parts[1] != "argon2id" || parts[2] != "v=19") return null
        val fields = parts[3].split(',').associate {
            val (k, v) = it.split('=', limit = 2).let { kv -> if (kv.size == 2) kv else return null }
            k to (v.toIntOrNull() ?: return null)
        }
        val p = Params(
            memory = fields["m"] ?: return null,
            iterations = fields["t"] ?: return null,
            parallelism = fields["p"] ?: return null,
        )
        // Refuse parameters a tampered row could use to make one verification enormous.
        if (p.memory !in 8..MAX_MEMORY || p.iterations !in 1..10 || p.parallelism !in 1..4) return null
        val salt = runCatching { unb64(parts[4]) }.getOrNull() ?: return null
        val hash = runCatching { unb64(parts[5]) }.getOrNull() ?: return null
        if (salt.size < 8 || hash.size < 16) return null
        return Parsed(p, salt, hash)
    }

    private fun derive(password: String, salt: ByteArray, p: Params, length: Int): ByteArray {
        val generator = Argon2BytesGenerator()
        generator.init(
            Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(p.memory)
                .withIterations(p.iterations)
                .withParallelism(p.parallelism)
                .withSalt(salt)
                .build(),
        )
        val out = ByteArray(length)
        generator.generateBytes(password.toByteArray(Charsets.UTF_8), out)
        return out
    }

    private companion object {
        const val SALT_LENGTH = 16
        const val HASH_LENGTH = 32
        const val MAX_MEMORY = 262_144 // 256 MiB

        private val encoder = Base64.getEncoder().withoutPadding()
        private val decoder = Base64.getDecoder()

        fun b64(bytes: ByteArray): String = encoder.encodeToString(bytes)
        fun unb64(text: String): ByteArray = decoder.decode(text)
    }
}

/** Password rules from ADR 0029. Returns null if acceptable, else a stable reason code. */
object PasswordPolicy {
    const val MIN_LENGTH = 12
    const val MAX_LENGTH = 256

    fun problem(password: String): String? = when {
        password.length < MIN_LENGTH -> "password_too_short"
        password.length > MAX_LENGTH -> "password_too_long"
        password.isBlank() -> "password_blank"
        else -> null
    }
}
