package io.github.martinzitka.trailog.server.config

import io.github.martinzitka.trailog.server.auth.Secrets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcConfigTest {
    private val secret = "cs-" + Secrets.token(24)
    private val base = mapOf(
        "TRAILOG_JWT_SECRET" to Secrets.token(32),
        "TRAILOG_PUBLIC_URL" to "https://trailog.example",
    )
    private val oidc = mapOf(
        "TRAILOG_OIDC_ISSUER" to "https://auth.example/application/o/trailog/",
        "TRAILOG_OIDC_CLIENT_ID" to "trailog",
        "TRAILOG_OIDC_CLIENT_SECRET" to secret,
    )

    private fun parse(env: Map<String, String>) = AuthConfig.fromEnvironment(env).oidc

    @Test
    fun `absent means off`() {
        assertNull(parse(base))
    }

    @Test
    fun `the three required settings turn it on, with defaults for the rest`() {
        val config = assertNotNull(parse(base + oidc))
        assertEquals("https://auth.example/application/o/trailog/", config.issuer)
        assertEquals("trailog", config.clientId)
        assertEquals(secret, config.clientSecret)
        assertNull(config.requiredGroup)
        assertEquals("Single sign-on", config.displayName)
        assertEquals(listOf("openid", "profile", "email"), config.scopes)
    }

    @Test
    fun `optional settings`() {
        val config = assertNotNull(
            parse(
                base + oidc + mapOf(
                    "TRAILOG_OIDC_REQUIRED_GROUP" to "trailog-users",
                    "TRAILOG_OIDC_DISPLAY_NAME" to "Authentik",
                    "TRAILOG_OIDC_SCOPES" to "openid profile, groups",
                ),
            ),
        )
        assertEquals("trailog-users", config.requiredGroup)
        assertEquals("Authentik", config.displayName)
        assertEquals(listOf("openid", "profile", "groups"), config.scopes)
    }

    @Test
    fun `a partial configuration is a startup error`() {
        for (key in oidc.keys) {
            val e = assertFailsWith<IllegalArgumentException>(key) { parse(base + oidc - key) }
            assertTrue(key in e.message!!, e.message)
        }
        assertFailsWith<IllegalArgumentException> { parse(base + ("TRAILOG_OIDC_REQUIRED_GROUP" to "x")) }
        assertFailsWith<IllegalArgumentException> { parse(base + ("TRAILOG_OIDC_DISPLAY_NAME" to "x")) }
    }

    @Test
    fun `the issuer must be https, except on loopback`() {
        listOf(
            "http://auth.example/application/o/trailog/",
            "auth.example",
            "ftp://auth.example/",
            "https://auth.example/?x=1",
            "https://auth.example/#f",
            "https://user@auth.example/",
            "http://10.0.0.1/",
        ).forEach {
            assertFailsWith<IllegalArgumentException>(it) { parse(base + oidc + ("TRAILOG_OIDC_ISSUER" to it)) }
        }
        listOf("http://127.0.0.1:9000/x/", "http://localhost:9000", "http://[::1]:9000/", "https://auth.example").forEach {
            assertEquals(it, parse(base + oidc + ("TRAILOG_OIDC_ISSUER" to it))!!.issuer)
        }
    }

    @Test
    fun `scopes must include openid`() {
        assertFailsWith<IllegalArgumentException> { parse(base + oidc + ("TRAILOG_OIDC_SCOPES" to "profile email")) }
        assertFailsWith<IllegalArgumentException> { parse(base + oidc + ("TRAILOG_OIDC_SCOPES" to "openid \"x\"")) }
    }

    @Test
    fun `the client secret can come from a file and never appears in toString`(@TempDir dir: File) {
        val file = File(dir, "oidc").apply { writeText("$secret\n") }
        val env = base + oidc - "TRAILOG_OIDC_CLIENT_SECRET" + ("TRAILOG_OIDC_CLIENT_SECRET_FILE" to file.path)
        val config = assertNotNull(parse(env))
        assertEquals(secret, config.clientSecret)
        assertFalse(secret in config.toString())
        assertFalse(secret in AuthConfig.fromEnvironment(env).toString())
    }
}
