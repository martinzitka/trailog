package io.github.martinzitka.trailog.server

import io.github.martinzitka.trailog.server.config.ServerConfig
import io.github.martinzitka.trailog.server.http.installHttp
import io.github.martinzitka.trailog.server.http.healthRoutes
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import javax.sql.DataSource

/**
 * The whole server as a Ktor module. Tests install it with a Testcontainers data source; [main]
 * installs it with the configured pool. Nothing here reads the environment.
 */
fun Application.trailog(config: ServerConfig, dataSource: DataSource) {
    installHttp(config)
    routing {
        healthRoutes(dataSource)
    }
}
