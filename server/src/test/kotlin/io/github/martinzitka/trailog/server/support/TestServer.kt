package io.github.martinzitka.trailog.server.support

import io.github.martinzitka.trailog.server.config.ServerConfig
import io.github.martinzitka.trailog.server.trailog
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication

fun testConfig(corsOrigins: List<String> = emptyList()): ServerConfig =
    ServerConfig(
        host = "127.0.0.1",
        port = 0,
        database = TestDatabase.config,
        corsOrigins = corsOrigins,
    )

/** Runs [block] against the full server module, backed by the shared PostGIS container. */
fun withServer(
    config: ServerConfig = testConfig(),
    block: suspend ApplicationTestBuilder.() -> Unit,
) = testApplication {
    application { trailog(config, TestDatabase.dataSource) }
    block()
}
