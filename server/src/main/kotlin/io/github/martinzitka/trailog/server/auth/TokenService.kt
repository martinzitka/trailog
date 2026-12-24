package io.github.martinzitka.trailog.server.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import io.github.martinzitka.trailog.server.config.AuthConfig
import java.time.Clock
import java.util.Date
import java.util.UUID

/** What a client receives on sign-in or refresh. */
class Tokens(
    val accessToken: String,
    val refreshToken: IssuedRefreshToken,
    val sessionId: UUID,
) {
    /** Access token lifetime in seconds. */
    val expiresIn: Long get() = AuthLimits.ACCESS_TOKEN.seconds

    override fun toString(): String = "Tokens(session=$sessionId)"
}

sealed interface RefreshOutcome {
    class Success(val tokens: Tokens) : RefreshOutcome
    data object Invalid : RefreshOutcome
    data object Reused : RefreshOutcome
}

/**
 * Access JWTs and the session lifecycle around them (ADR 0029).
 *
 * The access token is HS256 with `iss` and `aud` both the server's public origin, `sub` the user
 * id and `sid` the session id. Its signature and expiry are not enough on their own: every
 * request also asks [SessionStore.live], so revocation takes effect at once.
 */
class TokenService(
    private val config: AuthConfig,
    private val sessions: SessionStore,
    private val clock: Clock,
) {
    private val algorithm = Algorithm.HMAC256(config.jwtSecret)

    /** Checks signature, algorithm, issuer, audience and expiry, against the injected clock. */
    val verifier: JWTVerifier =
        (
            JWT.require(algorithm)
                .withIssuer(config.publicUrl)
                .withAudience(config.publicUrl)
                .withClaimPresence(SESSION_CLAIM)
                .acceptLeeway(0) as JWTVerifier.BaseVerification
            ).build(clock)

    fun startSession(
        userId: UUID,
        clientType: ClientType,
        userAgent: String?,
        method: SessionMethod = SessionMethod.PASSWORD,
    ): Tokens {
        val session = sessions.create(userId, clientType, userAgent, clock.instant(), method)
        return Tokens(accessToken(userId, session.sessionId), session.refreshToken, session.sessionId)
    }

    fun refresh(refreshToken: String, channel: ClientType, userAgent: String?): RefreshOutcome =
        when (val r = sessions.rotate(refreshToken, channel, userAgent, clock.instant())) {
            is RotationResult.Rotated ->
                RefreshOutcome.Success(Tokens(accessToken(r.userId, r.sessionId), r.refreshToken, r.sessionId))
            RotationResult.Invalid -> RefreshOutcome.Invalid
            RotationResult.Reused -> RefreshOutcome.Reused
        }

    fun accessToken(userId: UUID, sessionId: UUID): String {
        val now = clock.instant()
        return JWT.create()
            .withIssuer(config.publicUrl)
            .withAudience(config.publicUrl)
            .withSubject(userId.toString())
            .withClaim(SESSION_CLAIM, sessionId.toString())
            .withIssuedAt(Date.from(now))
            .withExpiresAt(Date.from(now.plus(AuthLimits.ACCESS_TOKEN)))
            .sign(algorithm)
    }

    companion object {
        const val SESSION_CLAIM = "sid"
    }
}
