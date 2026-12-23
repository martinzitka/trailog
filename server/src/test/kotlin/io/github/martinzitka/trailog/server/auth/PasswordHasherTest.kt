package io.github.martinzitka.trailog.server.auth

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PasswordHasherTest {
    private val hasher = PasswordHasher()

    @Test
    fun `a hash verifies its own password and no other`() {
        val stored = hasher.hash("correct horse battery")
        assertTrue(hasher.verify("correct horse battery", stored))
        assertFalse(hasher.verify("correct horse batterY", stored))
    }

    @Test
    fun `hashes are PHC argon2id strings with OWASP parameters and a fresh salt`() {
        val a = hasher.hash("same password here")
        val b = hasher.hash("same password here")
        assertTrue(a.startsWith("\$argon2id\$v=19\$m=19456,t=2,p=1\$"), a)
        assertNotEquals(a, b)
    }

    @Test
    fun `a hash made with weaker parameters still verifies and asks for a rehash`() {
        val weak = PasswordHasher(PasswordHasher.Params(memory = 1024, iterations = 1, parallelism = 1))
        val stored = weak.hash("an older password")
        assertTrue(hasher.verify("an older password", stored))
        assertTrue(hasher.needsRehash(stored))
        assertFalse(hasher.needsRehash(hasher.hash("an older password")))
    }

    @Test
    fun `malformed or abusive stored strings verify as false`() {
        for (bad in listOf("", "plaintext", "\$argon2i\$v=19\$m=19456,t=2,p=1\$AAAAAAAAAAA\$AAAAAAAAAAAAAAAAAAAAAA", "\$argon2id\$v=19\$m=99999999,t=2,p=1\$AAAAAAAAAAAAAAAAAAAAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")) {
            assertFalse(hasher.verify("whatever password", bad), bad)
        }
    }

    @Test
    fun `the dummy verification never succeeds`() {
        assertFalse(hasher.verifyDummy("dummy-password-for-timing"))
    }

    @Test
    fun `password policy`() {
        assertEquals("password_too_short", PasswordPolicy.problem("short"))
        assertEquals("password_too_long", PasswordPolicy.problem("x".repeat(257)))
        assertEquals("password_blank", PasswordPolicy.problem(" ".repeat(12)))
        assertNull(PasswordPolicy.problem("long enough password"))
    }
}
