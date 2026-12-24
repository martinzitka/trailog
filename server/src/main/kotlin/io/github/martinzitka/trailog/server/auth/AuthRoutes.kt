package io.github.martinzitka.trailog.server.auth

import io.github.martinzitka.trailog.server.auth.oidc.OidcLogin
import io.github.martinzitka.trailog.server.auth.oidc.oidcRoutes
import io.github.martinzitka.trailog.server.config.ServerConfig
import io.github.martinzitka.trailog.server.http.ErrorBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.request.userAgent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Duration

// Request bodies. Not data classes, so no toString ever prints a password or token.

@Serializable
class LoginRequest(val username: String, val password: String, val clientType: ClientType)

@Serializable
class RegisterRequest(val inviteCode: String, val username: String, val password: String, val clientType: ClientType)

@Serializable
class RefreshRequest(val refreshToken: String)

@Serializable
class PasswordChangeRequest(val currentPassword: String, val newPassword: String)

// Responses.

/** `refreshToken` is present for mobile only; web gets it as a cookie. */
@Serializable
class TokenResponse(val accessToken: String, val refreshToken: String? = null, val expiresIn: Long)

@Serializable
data class MeResponse(val id: String, val username: String, val displayName: String?, val role: String)

@Serializable
data class SessionResponse(
    val id: String,
    val clientType: ClientType,
    val userAgent: String?,
    val createdAt: String,
    val lastUsedAt: String,
    val current: Boolean,
)

@Serializable
data class SessionsResponse(val sessions: List<SessionResponse>)

@Serializable
class InviteCreatedResponse(val id: String, val code: String, val expiresAt: String)

@Serializable
data class InviteResponse(
    val id: String,
    val createdBy: String?,
    val createdAt: String,
    val expiresAt: String,
    val usedAt: String?,
)

@Serializable
data class InvitesResponse(val invites: List<InviteResponse>)

/** The web refresh-token cookie. `__Host-` forces Secure, Path=/ and no Domain in the browser. */
const val REFRESH_COOKIE = "__Host-trailog_refresh"

/** Required on every cookie-authenticated request. A cross-site form cannot set a header. */
const val CLIENT_HEADER = "X-Trailog-Client"

/**
 * The `/api/v1` auth surface (ADR 0029). Everything here is JSON; unknown fields are a 400.
 *
 * Password sign-in, registration and password change exist only when
 * `TRAILOG_PASSWORD_LOGIN` is on; otherwise those routes are not registered at all and answer
 * 404 like any unknown path. Refresh, logout, sessions and `/me` always exist, because sessions
 * also come from the identity provider. The `/auth/oidc/` routes exist only when [oidc] is
 * configured (ADR 0030).
 */
fun Route.authRoutes(
    config: ServerConfig,
    tokens: TokenService,
    sessions: SessionStore,
    passwords: PasswordAuth,
    users: UserRepository,
    invites: InviteRepository,
    clock: Clock,
    oidc: OidcLogin? = null,
) {
    val webOrigins = webOrigins(config)

    suspend fun ApplicationCall.respondTokens(t: Tokens, clientType: ClientType, status: HttpStatusCode = HttpStatusCode.OK) =
        respondTokens(t, clientType, clock, status)

    route("/api/v1") {
        rateLimit(AUTH_RATE_LIMIT) {
            route("/auth") {
                // Unauthenticated: tells a client which sign-in buttons to show.
                get("/methods") {
                    call.respond(
                        buildJsonObject {
                            put("password", config.auth.passwordLogin)
                            if (oidc == null) {
                                put("oidc", JsonNull)
                            } else {
                                put("oidc", buildJsonObject { put("displayName", oidc.displayName) })
                            }
                        },
                    )
                }

                if (oidc != null) oidcRoutes(oidc, tokens, clock)

                if (config.auth.passwordLogin) {
                    post("/login") {
                        val body = call.receive<LoginRequest>()
                        val user = withContext(Dispatchers.IO) { passwords.authenticate(body.username, body.password) }
                        if (user == null) {
                            call.respond(HttpStatusCode.Unauthorized, ErrorBody("invalid_credentials"))
                            return@post
                        }
                        val t = withContext(Dispatchers.IO) {
                            tokens.startSession(user.id, body.clientType, call.request.userAgent())
                        }
                        call.respondTokens(t, body.clientType)
                    }

                    post("/register") {
                        val body = call.receive<RegisterRequest>()
                        if (body.inviteCode.isEmpty() || body.inviteCode.length > AuthLimits.MAX_TOKEN_LENGTH) {
                            call.respond(HttpStatusCode.BadRequest, ErrorBody("invalid_invite"))
                            return@post
                        }
                        if (!UserRepository.isValidUsername(body.username)) {
                            call.respond(HttpStatusCode.BadRequest, ErrorBody("invalid_username"))
                            return@post
                        }
                        PasswordPolicy.problem(body.password)?.let {
                            call.respond(HttpStatusCode.BadRequest, ErrorBody(it))
                            return@post
                        }
                        val result = withContext(Dispatchers.IO) {
                            passwords.register(body.inviteCode, body.username, body.password)
                        }
                        when (result) {
                            RegisterResult.InvalidInvite ->
                                call.respond(HttpStatusCode.BadRequest, ErrorBody("invalid_invite"))
                            RegisterResult.UsernameTaken ->
                                call.respond(HttpStatusCode.Conflict, ErrorBody("username_taken"))
                            is RegisterResult.Registered -> {
                                val t = withContext(Dispatchers.IO) {
                                    tokens.startSession(result.user.id, body.clientType, call.request.userAgent())
                                }
                                call.respondTokens(t, body.clientType, HttpStatusCode.Created)
                            }
                        }
                    }
                }

                post("/refresh") {
                    val channel = call.refreshChannel(webOrigins) ?: return@post
                    val outcome = withContext(Dispatchers.IO) {
                        tokens.refresh(channel.token, channel.clientType, call.request.userAgent())
                    }
                    when (outcome) {
                        is RefreshOutcome.Success -> call.respondTokens(outcome.tokens, channel.clientType)
                        RefreshOutcome.Invalid, RefreshOutcome.Reused -> {
                            if (channel.clientType == ClientType.WEB) {
                                call.response.header(HttpHeaders.SetCookie, refreshCookie("", 0))
                            }
                            call.respond(HttpStatusCode.Unauthorized, ErrorBody("invalid_token"))
                        }
                    }
                }

                // Authenticated by the refresh token, on its own channel, not by the access token:
                // signing out must work after the access token has expired. Always 204 once the
                // channel checks pass, whether or not the session was still live.
                post("/logout") {
                    val channel = call.refreshChannel(webOrigins) ?: return@post
                    withContext(Dispatchers.IO) {
                        sessions.revokeByRefreshToken(channel.token, channel.clientType, clock.instant())
                    }
                    if (channel.clientType == ClientType.WEB) {
                        call.response.header(HttpHeaders.SetCookie, refreshCookie("", 0))
                    }
                    call.respond(HttpStatusCode.NoContent)
                }

                authenticate(ACCESS) {
                    get("/sessions") {
                        val me = call.user()
                        val list = withContext(Dispatchers.IO) { sessions.list(me.userId, clock.instant()) }
                        call.respond(
                            SessionsResponse(
                                list.map {
                                    SessionResponse(
                                        id = it.id.toString(),
                                        clientType = it.clientType,
                                        userAgent = it.userAgent,
                                        createdAt = it.createdAt.toString(),
                                        lastUsedAt = it.lastUsedAt.toString(),
                                        current = it.id == me.sessionId,
                                    )
                                },
                            ),
                        )
                    }

                    delete("/sessions/{id}") {
                        val me = call.user()
                        val id = call.parameters["id"]?.let(::parseUuid)
                        val revoked = id != null && withContext(Dispatchers.IO) {
                            sessions.revoke(id, me.userId, RevokeReason.REVOKED, clock.instant())
                        }
                        if (revoked) {
                            call.respond(HttpStatusCode.NoContent)
                        } else {
                            call.respond(HttpStatusCode.NotFound, ErrorBody("not_found"))
                        }
                    }

                    if (config.auth.passwordLogin) {
                        post("/password") {
                            val me = call.user()
                            val body = call.receive<PasswordChangeRequest>()
                            val result = withContext(Dispatchers.IO) {
                                passwords.changePassword(me.userId, me.sessionId, body.currentPassword, body.newPassword)
                            }
                            when (result) {
                                PasswordChangeResult.Changed -> call.respond(HttpStatusCode.NoContent)
                                PasswordChangeResult.WrongPassword ->
                                    call.respond(HttpStatusCode.Forbidden, ErrorBody("invalid_credentials"))
                                is PasswordChangeResult.Rejected ->
                                    call.respond(HttpStatusCode.BadRequest, ErrorBody(result.reason))
                            }
                        }
                    }
                }
            }
        }

        authenticate(ACCESS) {
            get("/me") {
                val me = call.user()
                val user = withContext(Dispatchers.IO) { users.findById(me.userId) }
                if (user == null) {
                    call.respond(HttpStatusCode.Unauthorized, ErrorBody("unauthorized"))
                    return@get
                }
                call.respond(MeResponse(user.id.toString(), user.username, user.displayName, user.role.db))
            }

            route("/invites") {
                post {
                    val me = call.requireAdmin() ?: return@post
                    val invite = withContext(Dispatchers.IO) { invites.create(me.userId, clock.instant()) }
                    call.respond(
                        HttpStatusCode.Created,
                        InviteCreatedResponse(invite.id.toString(), invite.code, invite.expiresAt.toString()),
                    )
                }

                get {
                    call.requireAdmin() ?: return@get
                    val list = withContext(Dispatchers.IO) { invites.list() }
                    call.respond(
                        InvitesResponse(
                            list.map {
                                InviteResponse(
                                    id = it.id.toString(),
                                    createdBy = it.createdBy?.toString(),
                                    createdAt = it.createdAt.toString(),
                                    expiresAt = it.expiresAt.toString(),
                                    usedAt = it.usedAt?.toString(),
                                )
                            },
                        ),
                    )
                }

                delete("/{id}") {
                    call.requireAdmin() ?: return@delete
                    val id = call.parameters["id"]?.let(::parseUuid)
                    val deleted = id != null && withContext(Dispatchers.IO) { invites.delete(id) }
                    if (deleted) {
                        call.respond(HttpStatusCode.NoContent)
                    } else {
                        call.respond(HttpStatusCode.NotFound, ErrorBody("not_found"))
                    }
                }
            }
        }
    }
}

private suspend fun ApplicationCall.requireAdmin(): UserPrincipal? {
    val me = user()
    if (me.role != Role.ADMIN) {
        respond(HttpStatusCode.Forbidden, ErrorBody("forbidden"))
        return null
    }
    return me
}

private class RefreshChannel(val clientType: ClientType, val token: String)

/**
 * Where this request's refresh token comes from, or null after responding with an error.
 *
 * A request carrying the cookie or the client header is a web request, and must carry both the
 * header and an allowed `Origin`, else 403: those two together are the CSRF defence. Anything
 * else is a mobile request with the token in the body.
 */
private suspend fun ApplicationCall.refreshChannel(webOrigins: Set<String>): RefreshChannel? {
    val cookie = request.cookies[REFRESH_COOKIE]
    val header = request.headers[CLIENT_HEADER]
    if (cookie != null || header != null) {
        val origin = request.headers[HttpHeaders.Origin]
        if (header != "web" || origin == null || origin !in webOrigins) {
            respond(HttpStatusCode.Forbidden, ErrorBody("forbidden"))
            return null
        }
        if (cookie.isNullOrEmpty() || cookie.length > AuthLimits.MAX_TOKEN_LENGTH) {
            respond(HttpStatusCode.Unauthorized, ErrorBody("invalid_token"))
            return null
        }
        return RefreshChannel(ClientType.WEB, cookie)
    }
    val token = receive<RefreshRequest>().refreshToken
    if (token.isEmpty() || token.length > AuthLimits.MAX_TOKEN_LENGTH) {
        respond(HttpStatusCode.Unauthorized, ErrorBody("invalid_token"))
        return null
    }
    return RefreshChannel(ClientType.MOBILE, token)
}

/** The browser origins the web client may run on: the CORS allowlist and the server's own. */
internal fun webOrigins(config: ServerConfig): Set<String> = (config.corsOrigins + config.auth.publicUrl).toSet()

/**
 * A successful sign-in's response: mobile gets both tokens in the body; web gets the access token
 * in the body and the refresh token as the `__Host-` cookie.
 */
internal suspend fun ApplicationCall.respondTokens(
    t: Tokens,
    clientType: ClientType,
    clock: Clock,
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    when (clientType) {
        ClientType.MOBILE ->
            respond(status, TokenResponse(t.accessToken, t.refreshToken.value, t.expiresIn))
        ClientType.WEB -> {
            val maxAge = Duration.between(clock.instant(), t.refreshToken.expiresAt).seconds.coerceAtLeast(0)
            response.header(HttpHeaders.SetCookie, refreshCookie(t.refreshToken.value, maxAge))
            respond(status, TokenResponse(t.accessToken, null, t.expiresIn))
        }
    }
}

/** `Set-Cookie` for the refresh token; an empty [value] with [maxAge] 0 clears it. */
internal fun refreshCookie(value: String, maxAge: Long): String =
    "$REFRESH_COOKIE=$value; Max-Age=$maxAge; Path=/; Secure; HttpOnly; SameSite=Strict"
