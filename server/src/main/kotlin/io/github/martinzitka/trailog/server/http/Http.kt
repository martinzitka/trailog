package io.github.martinzitka.trailog.server.http

import io.github.martinzitka.trailog.server.config.ServerConfig
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.event.Level

private val log = LoggerFactory.getLogger("io.github.martinzitka.trailog.server.http")

/** The body of every error response: a stable machine code, never an exception message. */
@Serializable
data class ErrorBody(val error: String)

/**
 * Cross-cutting HTTP behaviour: JSON, security headers, CORS allowlist, error mapping and
 * request logging.
 *
 * Logging is deliberately poor (CLAUDE.md: coordinates stay out of logs). A request line is the
 * method, the path and the status: never the query string, a header or a body. An unhandled
 * exception logs its class only, because a message can carry whatever data was being processed.
 */
fun Application.installHttp(config: ServerConfig) {
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = false
                explicitNulls = false
            },
        )
    }

    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("Referrer-Policy", "no-referrer")
        header("X-Frame-Options", "DENY")
        header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
        // TLS terminates at the reverse proxy (CLAUDE.md: TLS only). Browsers ignore HSTS on
        // plain HTTP, so sending it unconditionally is harmless and correct behind the proxy.
        header(HttpHeaders.StrictTransportSecurity, "max-age=63072000; includeSubDomains")
        header("Cache-Control", "no-store")
    }

    if (config.corsOrigins.isNotEmpty()) {
        install(CORS) {
            config.corsOrigins.forEach { origin ->
                val (scheme, host) = origin.split("://", limit = 2)
                allowHost(host, schemes = listOf(scheme))
            }
            allowMethod(HttpMethod.Put)
            allowMethod(HttpMethod.Patch)
            allowMethod(HttpMethod.Delete)
            allowHeader(HttpHeaders.Authorization)
            allowHeader(HttpHeaders.ContentType)
            // Required on the cookie-authenticated auth routes (ADR 0029, CSRF).
            allowHeader("X-Trailog-Client")
            allowCredentials = true
        }
    }

    install(StatusPages) {
        // RateLimit answers 429 with an empty body; give it the same shape as every other error.
        status(HttpStatusCode.TooManyRequests) { call, status ->
            call.respond(status, ErrorBody("rate_limited"))
        }
        exception<BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorBody("bad_request"))
        }
        exception<io.ktor.server.plugins.BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorBody("bad_request"))
        }
        exception<Throwable> { call, cause ->
            log.error(
                "Unhandled exception on {} {}\n{}",
                call.request.httpMethod.value,
                call.request.path(),
                scrubbedTrace(cause),
            )
            call.respond(HttpStatusCode.InternalServerError, ErrorBody("internal_error"))
        }
    }

    install(CallLogging) {
        level = Level.INFO
        // The container health check hits /health every 30 s; logging it buries everything else.
        filter { call -> call.request.path() != "/health" }
        format { call ->
            "${call.request.httpMethod.value} ${call.request.path()} -> ${call.response.status()?.value}"
        }
    }
}

/**
 * An exception's class names and stack frames, without any message. Messages are where data
 * leaks: a PostgreSQL constraint violation, for one, quotes the failing row, coordinates included.
 */
fun scrubbedTrace(cause: Throwable): String = buildString {
    var current: Throwable? = cause
    var depth = 0
    while (current != null && depth < 8) {
        if (depth > 0) append("Caused by: ")
        append(current.javaClass.name).append('\n')
        current.stackTrace.take(30).forEach { append("\tat ").append(it).append('\n') }
        current = current.cause?.takeIf { it !== current }
        depth++
    }
}

/** Thrown by handlers for input that fails validation at the boundary. Carries no detail. */
class BadRequestException : RuntimeException("bad request")
