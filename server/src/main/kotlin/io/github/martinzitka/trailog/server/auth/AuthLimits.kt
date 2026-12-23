package io.github.martinzitka.trailog.server.auth

import java.time.Duration

/** Every lifetime and limit of ADR 0029, in one place. */
object AuthLimits {
    /** Access JWT validity. Short, because it is a bearer credential. */
    val ACCESS_TOKEN: Duration = Duration.ofMinutes(15)

    /** A refresh token not used within this is dead, even if its session is not. */
    val REFRESH_IDLE: Duration = Duration.ofDays(30)

    /** No amount of refreshing extends a session beyond this from its sign-in. */
    val SESSION_ABSOLUTE: Duration = Duration.ofDays(90)

    /**
     * Reuse of an already-rotated refresh token is forgiven within this window, if the
     * replacement is unused and the user agent matches: the refresh response was lost in transit.
     */
    val REUSE_GRACE: Duration = Duration.ofSeconds(10)

    /** An invite code expires after this. */
    val INVITE: Duration = Duration.ofDays(7)

    /** Random bytes in a refresh token (256 bits). */
    const val REFRESH_TOKEN_BYTES = 32

    /** Random bytes in an invite code (128 bits). */
    const val INVITE_CODE_BYTES = 16

    /** Requests per client address per [RATE_LIMIT_PERIOD] on the auth routes. */
    const val RATE_LIMIT_REQUESTS = 20
    val RATE_LIMIT_PERIOD: Duration = Duration.ofMinutes(1)

    /** Longest accepted value of a token or code at the boundary; anything longer is not ours. */
    const val MAX_TOKEN_LENGTH = 128

    /** User agents are stored truncated to the column's limit. */
    const val MAX_USER_AGENT_LENGTH = 256
}
