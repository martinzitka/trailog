package io.github.martinzitka.trailog.server.config

import io.github.martinzitka.trailog.server.auth.Secrets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerConfigTest {
    private val minimal = mapOf(
        "TRAILOG_DB_URL" to "jdbc:postgresql://db/trailog",
        "TRAILOG_DB_USER" to "trailog",
        "TRAILOG_DB_PASSWORD" to "s3cret-value",
        "TRAILOG_JWT_SECRET" to Secrets.token(32),
        "TRAILOG_PUBLIC_URL" to "https://trailog.example",
    )

    @Test
    fun `defaults apply to everything but the database`() {
        val config = ServerConfig.fromEnvironment(minimal)
        assertEquals(8080, config.port)
        assertEquals("0.0.0.0", config.host)
        assertEquals(emptyList(), config.corsOrigins)
    }

    @Test
    fun `a missing database password is an error, not a default`() {
        assertFailsWith<IllegalArgumentException> {
            ServerConfig.fromEnvironment(minimal - "TRAILOG_DB_PASSWORD")
        }
    }

    @Test
    fun `a value can come from a file, for Docker secrets`(@TempDir dir: File) {
        val secret = File(dir, "pw").apply { writeText("from-file\n") }
        val env = minimal - "TRAILOG_DB_PASSWORD" + ("TRAILOG_DB_PASSWORD_FILE" to secret.path)
        assertEquals("from-file", ServerConfig.fromEnvironment(env).database.password)
    }

    @Test
    fun `the password never appears in toString`() {
        assertFalse("s3cret-value" in ServerConfig.fromEnvironment(minimal).toString())
    }

    @Test
    fun `cors origins are parsed and validated`() {
        val config = ServerConfig.fromEnvironment(
            minimal + ("TRAILOG_CORS_ORIGINS" to "https://a.example, http://b.example:5173"),
        )
        assertEquals(listOf("https://a.example", "http://b.example:5173"), config.corsOrigins)
        assertFailsWith<IllegalArgumentException> {
            ServerConfig.fromEnvironment(minimal + ("TRAILOG_CORS_ORIGINS" to "*"))
        }
    }

    @Test
    fun `a bad port is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            ServerConfig.fromEnvironment(minimal + ("TRAILOG_PORT" to "99999"))
        }
    }

    @Test
    fun `database settings alone need only the database variables`() {
        val db = DatabaseConfig.fromEnvironment(minimal)
        assertEquals(ServerConfig.fromEnvironment(minimal).database, db)
        assertEquals(10, db.maxPoolSize)
        assertFailsWith<IllegalArgumentException> { DatabaseConfig.fromEnvironment(minimal - "TRAILOG_DB_URL") }
    }

    @Test
    fun `trusted proxies default to none and are validated at startup`() {
        assertTrue(ServerConfig.fromEnvironment(minimal).trustedProxies.isEmpty)
        val config = ServerConfig.fromEnvironment(
            minimal + ("TRAILOG_TRUSTED_PROXIES" to "192.0.2.10, 198.51.100.0/24,2001:db8::/32"),
        )
        assertEquals(
            "TrustedProxies(192.0.2.10/32, 198.51.100.0/24, 2001:db8:0:0:0:0:0:0/32)",
            config.trustedProxies.toString(),
        )
        val e = assertFailsWith<IllegalArgumentException> {
            ServerConfig.fromEnvironment(minimal + ("TRAILOG_TRUSTED_PROXIES" to "192.0.2.10, caddy"))
        }
        assertEquals("TRAILOG_TRUSTED_PROXIES: not an IP address or CIDR range: caddy", e.message)
    }
}
