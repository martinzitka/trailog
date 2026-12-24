package io.github.martinzitka.trailog.server.http

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import javax.sql.DataSource

@Serializable
data class Health(val status: String)

/**
 * Liveness plus a database round trip, for the container health check. Unauthenticated, and it
 * says nothing beyond up or down.
 */
fun Route.healthRoutes(dataSource: DataSource) {
    get("/health") {
        val up = runCatching {
            dataSource.connection.use { it.isValid(2) }
        }.getOrDefault(false)
        if (up) {
            call.respond(Health("ok"))
        } else {
            call.respond(HttpStatusCode.ServiceUnavailable, Health("unavailable"))
        }
    }
}
