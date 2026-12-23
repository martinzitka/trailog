package io.github.martinzitka.trailog.server.config

import io.github.martinzitka.trailog.server.auth.Secrets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthConfigTest {
    private val secret = Secrets.token(32)
    private val minimal = mapOf(
        "TRAILOG_JWT_SECRET" to secret,
        "TRAILOG_PUBLIC_URL" to "https://trailog.example",
    )

    @Test
    fun `password login defaults to on`() {
        val config = AuthConfig.fromEnvironment(minimal)
        assertTrue(config.passwordLogin)
        assertEquals("https://trailog.example", config.publicUrl)
        assertContentEquals(secret.toByteArray(), config.jwtSecret)
    }

    @Test
    fun `password login can be turned off, and only true or false is accepted`() {
        assertFalse(AuthConfig.fromEnvironment(minimal + ("TRAILOG_PASSWORD_LOGIN" to "false")).passwordLogin)
        assertTrue(AuthConfig.fromEnvironment(minimal + ("TRAILOG_PASSWORD_LOGIN" to "TRUE")).passwordLogin)
        assertFailsWith<IllegalArgumentException> {
            AuthConfig.fromEnvironment(minimal + ("TRAILOG_PASSWORD_LOGIN" to "no"))
        }
    }

    @Test
    fun `the JWT secret is required and at least 32 bytes`() {
        assertFailsWith<IllegalArgumentException> { AuthConfig.fromEnvironment(minimal - "TRAILOG_JWT_SECRET") }
        assertFailsWith<IllegalArgumentException> {
            AuthConfig.fromEnvironment(minimal + ("TRAILOG_JWT_SECRET" to "x".repeat(31)))
        }
        AuthConfig.fromEnvironment(minimal + ("TRAILOG_JWT_SECRET" to "x".repeat(32)))
    }

    @Test
    fun `the JWT secret can come from a file`(@TempDir dir: File) {
        val file = File(dir, "jwt").apply { writeText("$secret\n") }
        val env = minimal - "TRAILOG_JWT_SECRET" + ("TRAILOG_JWT_SECRET_FILE" to file.path)
        assertContentEquals(secret.toByteArray(), AuthConfig.fromEnvironment(env).jwtSecret)
    }

    @Test
    fun `the public URL is required and must be an origin`() {
        assertFailsWith<IllegalArgumentException> { AuthConfig.fromEnvironment(minimal - "TRAILOG_PUBLIC_URL") }
        listOf("trailog.example", "https://trailog.example/", "https://trailog.example/api", "ftp://x").forEach {
            assertFailsWith<IllegalArgumentException>(it) {
                AuthConfig.fromEnvironment(minimal + ("TRAILOG_PUBLIC_URL" to it))
            }
        }
        assertEquals(
            "http://localhost:8080",
            AuthConfig.fromEnvironment(minimal + ("TRAILOG_PUBLIC_URL" to "http://localhost:8080")).publicUrl,
        )
    }

    @Test
    fun `the secret never appears in toString, nor in the server config's`() {
        assertFalse(secret in AuthConfig.fromEnvironment(minimal).toString())
        val server = ServerConfig.fromEnvironment(
            minimal + mapOf(
                "TRAILOG_DB_URL" to "jdbc:postgresql://db/trailog",
                "TRAILOG_DB_USER" to "trailog",
                "TRAILOG_DB_PASSWORD" to "pw-${Secrets.token(8)}",
            ),
        )
        assertFalse(secret in server.toString())
    }

    @Test
    fun `the server config requires the auth settings`() {
        assertFailsWith<IllegalArgumentException> {
            ServerConfig.fromEnvironment(
                mapOf(
                    "TRAILOG_DB_URL" to "jdbc:postgresql://db/trailog",
                    "TRAILOG_DB_USER" to "trailog",
                    "TRAILOG_DB_PASSWORD" to "pw",
                ),
            )
        }
    }
}
