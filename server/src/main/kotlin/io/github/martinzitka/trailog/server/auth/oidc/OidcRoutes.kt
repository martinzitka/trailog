package io.github.martinzitka.trailog.server.auth.oidc

import io.github.martinzitka.trailog.server.auth.ClientType
import io.github.martinzitka.trailog.server.auth.SessionMethod
import io.github.martinzitka.trailog.server.auth.TokenService
import io.github.martinzitka.trailog.server.auth.respondTokens
import io.github.martinzitka.trailog.server.http.ErrorBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.userAgent
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.time.Clock

/** Not a data class, so no toString ever prints the code or verifier. */
@Serializable
class OidcExchangeRequest(val code: String, val codeVerifier: String, val clientType: ClientType)

/**
 * `/api/v1/auth/oidc/{start,callback,exchange}` (ADR 0030). Registered inside the rate-limited
 * `/auth` route, and only when an identity provider is configured.
 *
 * Start and callback are browser navigations, so they answer with redirects; a request that
 * cannot be tied to a safe redirect target gets a plain JSON 400 instead.
 */
internal fun Route.oidcRoutes(oidc: OidcLogin, tokens: TokenService, clock: Clock) {
    route("/oidc") {
        get("/start") {
            val q = call.request.queryParameters
            val request = oidc.parseStart(
                clientType = q["clientType"],
                redirectUri = q["redirectUri"],
                codeChallenge = q["codeChallenge"],
                codeChallengeMethod = q["codeChallengeMethod"],
                clientState = q["state"],
            )
            if (request == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorBody("invalid_request"))
                return@get
            }
            val location = try {
                withContext(Dispatchers.IO) { oidc.start(request) }
            } catch (_: IdpUnavailableException) {
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorBody("idp_unavailable"))
                return@get
            }
            call.respondRedirect(location.toString(), permanent = false)
        }

        get("/callback") {
            val q = call.request.queryParameters
            val result = withContext(Dispatchers.IO) { oidc.callback(q["code"], q["state"], q["error"]) }
            when (result) {
                CallbackResult.InvalidState -> call.respond(HttpStatusCode.BadRequest, ErrorBody("invalid_state"))
                is CallbackResult.Redirect -> call.respondRedirect(result.location, permanent = false)
            }
        }

        post("/exchange") {
            val body = call.receive<OidcExchangeRequest>()
            val userId = withContext(Dispatchers.IO) { oidc.exchange(body.code, body.codeVerifier, body.clientType) }
            if (userId == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorBody("invalid_grant"))
                return@post
            }
            val t = withContext(Dispatchers.IO) {
                tokens.startSession(userId, body.clientType, call.request.userAgent(), SessionMethod.OIDC)
            }
            call.respondTokens(t, body.clientType, clock)
        }
    }
}
