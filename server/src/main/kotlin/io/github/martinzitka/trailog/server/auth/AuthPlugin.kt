package io.github.martinzitka.trailog.server.auth

import io.github.martinzitka.trailog.server.http.ErrorBody
import io.github.martinzitka.trailog.server.http.TrustedProxies
import io.github.martinzitka.trailog.server.http.clientAddress
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.response.respond
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Clock
import java.util.UUID
import kotlin.time.toKotlinDuration

/** The authenticated caller: whose data a request may touch, and through which session. */
data class UserPrincipal(val userId: UUID, val sessionId: UUID, val role: Role)

/** Name of the access-token provider, for `authenticate(ACCESS)`. */
const val ACCESS = "access"

/** Rate limit applied to every `/api/v1/auth/` route, per client address. */
val AUTH_RATE_LIMIT = RateLimitName("auth")

/** The caller of a route inside `authenticate(ACCESS)`. */
fun ApplicationCall.user(): UserPrincipal =
    checkNotNull(principal<UserPrincipal>()) { "route is not inside authenticate(ACCESS)" }

/**
 * Bearer access-token authentication and the auth rate limiter.
 *
 * A token is accepted only if its signature, issuer, audience and expiry check out *and* the
 * session it names is live and its user is not disabled. The role comes from the database, not
 * the token, so demoting an admin takes effect on their next request.
 *
 * @param trustedProxies reverse proxies whose `X-Forwarded-For` keys the rate limiter (ADR 0037).
 */
fun Application.installAuth(
    tokens: TokenService,
    sessions: SessionStore,
    clock: Clock,
    trustedProxies: TrustedProxies = TrustedProxies.NONE,
) {
    install(Authentication) {
        jwt(ACCESS) {
            verifier(tokens.verifier)
            validate { credential ->
                val userId = credential.payload.subject?.let(::parseUuid) ?: return@validate null
                val sessionId = credential.payload.getClaim(TokenService.SESSION_CLAIM).asString()
                    ?.let(::parseUuid) ?: return@validate null
                withContext(Dispatchers.IO) { sessions.live(sessionId, userId, clock.instant()) }
                    ?.let { UserPrincipal(it.userId, it.sessionId, it.role) }
            }
            challenge { _, _ ->
                call.respond(HttpStatusCode.Unauthorized, ErrorBody("unauthorized"))
            }
        }
    }

    // Keyed by the client's address: the connection's, or behind a trusted reverse proxy the one
    // it forwarded (ADR 0037). Without the allowlist every request behind a proxy would share one
    // bucket, and one person's failed sign-ins would lock everyone out.
    install(RateLimit) {
        register(AUTH_RATE_LIMIT) {
            rateLimiter(
                limit = AuthLimits.RATE_LIMIT_REQUESTS,
                refillPeriod = AuthLimits.RATE_LIMIT_PERIOD.toKotlinDuration(),
            )
            requestKey { call -> call.clientAddress(trustedProxies) }
        }
    }
}

internal fun parseUuid(text: String): UUID? =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() }
