package io.github.martinzitka.trailog.server.auth.oidc

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UsernameDerivationTest {
    @Test
    fun `preferred_username is used when it is already a valid username`() {
        assertEquals("jana.n_1-x", OidcLogin.baseUsername("jana.n_1-x", "Jana"))
    }

    @Test
    fun `accents are dropped and other characters become dashes`() {
        assertEquals("Jana-Novakova", OidcLogin.sanitiseUsername("Jana Nováková"))
        assertEquals("jana-example.org", OidcLogin.sanitiseUsername("jana@example.org"))
        assertEquals("a-b", OidcLogin.sanitiseUsername("  a / b  "))
    }

    @Test
    fun `falls back to name, then to user`() {
        assertEquals("Zdenek", OidcLogin.baseUsername("日本", "Zdeněk"))
        assertEquals("Zdenek", OidcLogin.baseUsername(null, "Zdeněk"))
        assertEquals("user", OidcLogin.baseUsername(null, null))
        assertEquals("user", OidcLogin.baseUsername("---", "!!!"))
        assertNull(OidcLogin.sanitiseUsername("日本"))
    }

    @Test
    fun `long names are cut to 64 characters, suffix included`() {
        val long = "a".repeat(100)
        assertEquals(64, OidcLogin.sanitiseUsername(long)!!.length)
        val suffixed = OidcLogin.withSuffix(OidcLogin.sanitiseUsername(long)!!, 12)
        assertEquals(64, suffixed.length)
        assertEquals("-12", suffixed.takeLast(3))
        assertEquals("bob-2", OidcLogin.withSuffix("bob", 2))
    }
}
