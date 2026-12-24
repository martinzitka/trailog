package io.github.martinzitka.trailog.server.support

import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.config.AuthConfig
import io.github.martinzitka.trailog.server.config.OidcConfig
import io.github.martinzitka.trailog.server.config.ServerConfig
import io.github.martinzitka.trailog.server.trailog
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Clock

/** The public origin test tokens are issued for. */
const val TEST_PUBLIC_URL = "https://trailog.test"

/** A JWT key made fresh for this test run: nothing secret-looking is checked in. */
val testJwtSecret: ByteArray = Secrets.token(48).toByteArray(Charsets.UTF_8)

fun testAuthConfig(passwordLogin: Boolean = true, oidc: OidcConfig? = null): AuthConfig =
    AuthConfig(jwtSecret = testJwtSecret, publicUrl = TEST_PUBLIC_URL, passwordLogin = passwordLogin, oidc = oidc)

fun testConfig(
    corsOrigins: List<String> = emptyList(),
    auth: AuthConfig = testAuthConfig(),
): ServerConfig =
    ServerConfig(
        host = "127.0.0.1",
        port = 0,
        database = TestDatabase.config,
        corsOrigins = corsOrigins,
        auth = auth,
    )

/** Runs [block] against the full server module, backed by the shared PostGIS container. */
fun withServer(
    config: ServerConfig = testConfig(),
    clock: Clock = Clock.systemUTC(),
    block: suspend ApplicationTestBuilder.() -> Unit,
) = testApplication {
    application { trailog(config, TestDatabase.dataSource, clock) }
    block()
}
