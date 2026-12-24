package io.github.martinzitka.trailog.remote

import kotlinx.serialization.Serializable

// Wire shapes of the server's auth API (ADR 0029, ADR 0030; server/.../auth/AuthRoutes.kt).
//
// The server rejects unknown fields in request bodies, so the request classes carry exactly the
// fields it expects. Responses are read leniently (unknown fields ignored), so a newer server
// adding a field does not break an older app.
//
// Classes that carry a credential are not data classes: no generated toString can ever print a
// password or a token.

/** `GET /api/v1/auth/methods`: which sign-in buttons to show. */
@Serializable
data class AuthMethods(val password: Boolean, val oidc: OidcMethod? = null)

@Serializable
data class OidcMethod(val displayName: String)

/** `GET /api/v1/me`. Not a secret: it is shown on screen and cached in ordinary preferences. */
@Serializable
data class Account(
    val id: String,
    val username: String,
    val displayName: String? = null,
    val role: String,
)

@Serializable
internal class LoginRequest(val username: String, val password: String, val clientType: String)

@Serializable
internal class RefreshRequest(val refreshToken: String)

@Serializable
internal class OidcExchangeRequest(val code: String, val codeVerifier: String, val clientType: String)

/** A mobile sign-in or refresh always carries the refresh token in the body. */
@Serializable
internal class TokenResponse(val accessToken: String, val refreshToken: String? = null, val expiresIn: Long)

/** The server's error body, `{"error": "<stable code>"}`. */
@Serializable
internal class ErrorBody(val error: String)

/** The server's name for this kind of client: refresh token in the body, not a cookie. */
internal const val MOBILE = "mobile"
