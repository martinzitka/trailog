package io.github.martinzitka.trailog.server.auth

import io.github.martinzitka.trailog.server.db.transaction
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** Which kind of client a session belongs to, and so which channel its refresh token uses. */
@Serializable
enum class ClientType(val db: String) {
    /** Refresh token in the `__Host-trailog_refresh` cookie. */
    @SerialName("web")
    WEB("web"),

    /** Refresh token in the request body. */
    @SerialName("mobile")
    MOBILE("mobile"),
    ;

    companion object {
        fun of(db: String): ClientType = entries.first { it.db == db }
    }
}

/** How a session was established. */
enum class SessionMethod(val db: String) {
    PASSWORD("password"),

    /** Through the OpenID Connect identity provider (ADR 0030). */
    OIDC("oidc"),
}

enum class RevokeReason(val db: String) {
    LOGOUT("logout"),
    REVOKED("revoked"),
    REUSE("reuse"),
    PASSWORD_CHANGED("password_changed"),
    DISABLED("disabled"),
}

/** A refresh token handed to a client. [value] is shown once and never stored. */
class IssuedRefreshToken(val value: String, val expiresAt: Instant) {
    override fun toString(): String = "IssuedRefreshToken(value=***, expiresAt=$expiresAt)"
}

/** A fresh session and the first token of its family. */
class NewSession(val sessionId: UUID, val refreshToken: IssuedRefreshToken)

/** What a live session lets the bearer of its access token be. */
data class LiveSession(val userId: UUID, val sessionId: UUID, val role: Role)

data class SessionInfo(
    val id: UUID,
    val clientType: ClientType,
    val userAgent: String?,
    val createdAt: Instant,
    val lastUsedAt: Instant,
)

sealed interface RotationResult {
    class Rotated(val userId: UUID, val sessionId: UUID, val refreshToken: IssuedRefreshToken) : RotationResult

    /** Unknown, expired, revoked, disabled, or presented on the wrong channel. Nothing changed. */
    data object Invalid : RotationResult

    /** An already-used token outside the grace window: the session has been revoked. */
    data object Reused : RotationResult
}

/**
 * Sessions and their refresh-token families over `auth_sessions` and `refresh_tokens` (ADR 0029).
 *
 * Every query that acts for a user names that user's id, so a session id from another tenant
 * matches nothing. Refresh tokens are looked up by their SHA-256 only: the token is the
 * credential, and its row says which user it belongs to.
 */
class SessionStore(private val dataSource: DataSource) {

    fun create(
        userId: UUID,
        clientType: ClientType,
        userAgent: String?,
        now: Instant,
        method: SessionMethod = SessionMethod.PASSWORD,
    ): NewSession =
        dataSource.transaction { c ->
            val sessionId = UUID.randomUUID()
            val expiresAt = now.plus(AuthLimits.SESSION_ABSOLUTE)
            c.prepareStatement(
                """
                INSERT INTO auth_sessions (id, user_id, client_type, method, user_agent, created_at, last_used_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { st ->
                st.setObject(1, sessionId)
                st.setObject(2, userId)
                st.setString(3, clientType.db)
                st.setString(4, method.db)
                st.setString(5, normaliseUserAgent(userAgent))
                st.setTimestamp(6, Timestamp.from(now))
                st.setTimestamp(7, Timestamp.from(now))
                st.setTimestamp(8, Timestamp.from(expiresAt))
                st.executeUpdate()
            }
            val token = insertToken(c, sessionId, userId, now, minOf(now.plus(AuthLimits.REFRESH_IDLE), expiresAt))
            NewSession(sessionId, token)
        }

    /**
     * Exchanges [token] for its successor, applying reuse detection and the grace window.
     *
     * The session row is locked (`FOR UPDATE`) before the token row is read, so every rotation
     * in one family is serialised: two concurrent refreshes with one token cannot both rotate it.
     * The second one finds the token used and is judged as reuse, grace window included.
     */
    fun rotate(token: String, channel: ClientType, userAgent: String?, now: Instant): RotationResult {
        val hash = Secrets.sha256(token)
        val result = dataSource.transaction { c ->
            val sessionId = c.prepareStatement("SELECT session_id FROM refresh_tokens WHERE token_hash = ?").use { st ->
                st.setBytes(1, hash)
                st.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
            } ?: return@transaction RotationResult.Invalid

            val session = lockSession(c, sessionId) ?: return@transaction RotationResult.Invalid
            if (session.clientType != channel) return@transaction RotationResult.Invalid
            if (session.revoked || !session.expiresAt.isAfter(now) || session.userDisabled) {
                return@transaction RotationResult.Invalid
            }
            val presented = lockToken(c, hash) ?: return@transaction RotationResult.Invalid
            val refreshExpiry = minOf(now.plus(AuthLimits.REFRESH_IDLE), session.expiresAt)

            if (presented.usedAt == null) {
                if (!presented.expiresAt.isAfter(now)) return@transaction RotationResult.Invalid
                val next = insertToken(c, session.id, session.userId, now, refreshExpiry)
                c.prepareStatement("UPDATE refresh_tokens SET used_at = ?, replaced_by = ? WHERE token_hash = ?").use { st ->
                    st.setTimestamp(1, Timestamp.from(now))
                    st.setBytes(2, Secrets.sha256(next.value))
                    st.setBytes(3, hash)
                    st.executeUpdate()
                }
                touch(c, session.id, now)
                return@transaction RotationResult.Rotated(session.userId, session.id, next)
            }

            // Reuse. Forgiven only if the response carrying the replacement was plausibly lost.
            val replacement = presented.replacedBy?.let { lockToken(c, it) }
            val graceStart = now.minus(AuthLimits.REUSE_GRACE)
            val forgiven = replacement != null &&
                replacement.usedAt == null &&
                replacement.createdAt.isAfter(graceStart) &&
                normaliseUserAgent(userAgent) == session.userAgent
            if (forgiven) {
                c.prepareStatement("DELETE FROM refresh_tokens WHERE token_hash = ? AND session_id = ?").use { st ->
                    st.setBytes(1, presented.replacedBy)
                    st.setObject(2, session.id)
                    st.executeUpdate()
                }
                val next = insertToken(c, session.id, session.userId, now, refreshExpiry)
                c.prepareStatement("UPDATE refresh_tokens SET replaced_by = ? WHERE token_hash = ?").use { st ->
                    st.setBytes(1, Secrets.sha256(next.value))
                    st.setBytes(2, hash)
                    st.executeUpdate()
                }
                touch(c, session.id, now)
                return@transaction RotationResult.Rotated(session.userId, session.id, next)
            }

            revoke(c, session.id, session.userId, RevokeReason.REUSE, now)
            log.warn("Refresh token reuse detected; session {} revoked", session.id)
            RotationResult.Reused
        }
        return result
    }

    /**
     * The session named by an access token, if it is still live: not revoked, not past its
     * absolute lifetime, and its user not disabled. Role is read fresh, not from the token.
     */
    fun live(sessionId: UUID, userId: UUID, now: Instant): LiveSession? =
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                SELECT u.role FROM auth_sessions s JOIN users u ON u.id = s.user_id
                WHERE s.id = ? AND s.user_id = ? AND s.revoked_at IS NULL AND s.expires_at > ?
                  AND u.disabled_at IS NULL
                """.trimIndent(),
            ).use { st ->
                st.setObject(1, sessionId)
                st.setObject(2, userId)
                st.setTimestamp(3, Timestamp.from(now))
                st.executeQuery().use { rs ->
                    if (rs.next()) LiveSession(userId, sessionId, Role.of(rs.getString(1))) else null
                }
            }
        }

    /** The user's live sessions, oldest first. */
    fun list(userId: UUID, now: Instant): List<SessionInfo> =
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                SELECT id, client_type, user_agent, created_at, last_used_at FROM auth_sessions
                WHERE user_id = ? AND revoked_at IS NULL AND expires_at > ?
                ORDER BY created_at, id
                """.trimIndent(),
            ).use { st ->
                st.setObject(1, userId)
                st.setTimestamp(2, Timestamp.from(now))
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                SessionInfo(
                                    id = rs.getObject("id", UUID::class.java),
                                    clientType = ClientType.of(rs.getString("client_type")),
                                    userAgent = rs.getString("user_agent"),
                                    createdAt = rs.getTimestamp("created_at").toInstant(),
                                    lastUsedAt = rs.getTimestamp("last_used_at").toInstant(),
                                ),
                            )
                        }
                    }
                }
            }
        }

    /** Revokes one of [userId]'s live sessions. False if it is not theirs, unknown or already dead. */
    fun revoke(sessionId: UUID, userId: UUID, reason: RevokeReason, now: Instant): Boolean =
        dataSource.connection.use { c -> revoke(c, sessionId, userId, reason, now) }

    /** Revokes every live session of [userId] except [keep]. */
    fun revokeOthers(userId: UUID, keep: UUID, reason: RevokeReason, now: Instant): Int =
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                UPDATE auth_sessions SET revoked_at = ?, revoke_reason = ?
                WHERE user_id = ? AND id <> ? AND revoked_at IS NULL
                """.trimIndent(),
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.setString(2, reason.db)
                st.setObject(3, userId)
                st.setObject(4, keep)
                st.executeUpdate()
            }
        }

    /**
     * Logout by refresh token: revokes the session the token belongs to, provided it is presented
     * on its own client type's channel. Any token of the family will do, used or not: ending a
     * session can only take access away. Returns false if nothing matched.
     */
    fun revokeByRefreshToken(token: String, channel: ClientType, now: Instant): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                UPDATE auth_sessions s SET revoked_at = ?, revoke_reason = 'logout'
                FROM refresh_tokens t
                WHERE t.token_hash = ? AND s.id = t.session_id AND s.user_id = t.user_id
                  AND s.client_type = ? AND s.revoked_at IS NULL
                """.trimIndent(),
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.setBytes(2, Secrets.sha256(token))
                st.setString(3, channel.db)
                st.executeUpdate() == 1
            }
        }

    private class LockedSession(
        val id: UUID,
        val userId: UUID,
        val clientType: ClientType,
        val userAgent: String?,
        val expiresAt: Instant,
        val revoked: Boolean,
        val userDisabled: Boolean,
    )

    private class LockedToken(
        val createdAt: Instant,
        val expiresAt: Instant,
        val usedAt: Instant?,
        val replacedBy: ByteArray?,
    )

    private fun lockSession(c: Connection, sessionId: UUID): LockedSession? =
        c.prepareStatement(
            """
            SELECT s.id, s.user_id, s.client_type, s.user_agent, s.expires_at, s.revoked_at, u.disabled_at
            FROM auth_sessions s JOIN users u ON u.id = s.user_id
            WHERE s.id = ?
            FOR UPDATE OF s
            """.trimIndent(),
        ).use { st ->
            st.setObject(1, sessionId)
            st.executeQuery().use { rs ->
                if (!rs.next()) return null
                LockedSession(
                    id = rs.getObject("id", UUID::class.java),
                    userId = rs.getObject("user_id", UUID::class.java),
                    clientType = ClientType.of(rs.getString("client_type")),
                    userAgent = rs.getString("user_agent"),
                    expiresAt = rs.getTimestamp("expires_at").toInstant(),
                    revoked = rs.getTimestamp("revoked_at") != null,
                    userDisabled = rs.getTimestamp("disabled_at") != null,
                )
            }
        }

    private fun lockToken(c: Connection, hash: ByteArray): LockedToken? =
        c.prepareStatement(
            "SELECT created_at, expires_at, used_at, replaced_by FROM refresh_tokens WHERE token_hash = ? FOR UPDATE",
        ).use { st ->
            st.setBytes(1, hash)
            st.executeQuery().use { rs -> if (rs.next()) rs.toLockedToken() else null }
        }

    private fun ResultSet.toLockedToken() = LockedToken(
        createdAt = getTimestamp("created_at").toInstant(),
        expiresAt = getTimestamp("expires_at").toInstant(),
        usedAt = getTimestamp("used_at")?.toInstant(),
        replacedBy = getBytes("replaced_by"),
    )

    private fun insertToken(c: Connection, sessionId: UUID, userId: UUID, now: Instant, expiresAt: Instant): IssuedRefreshToken {
        val value = Secrets.token(AuthLimits.REFRESH_TOKEN_BYTES)
        c.prepareStatement(
            "INSERT INTO refresh_tokens (token_hash, session_id, user_id, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
        ).use { st ->
            st.setBytes(1, Secrets.sha256(value))
            st.setObject(2, sessionId)
            st.setObject(3, userId)
            st.setTimestamp(4, Timestamp.from(now))
            st.setTimestamp(5, Timestamp.from(expiresAt))
            st.executeUpdate()
        }
        return IssuedRefreshToken(value, expiresAt)
    }

    private fun touch(c: Connection, sessionId: UUID, now: Instant) {
        c.prepareStatement("UPDATE auth_sessions SET last_used_at = ? WHERE id = ?").use { st ->
            st.setTimestamp(1, Timestamp.from(now))
            st.setObject(2, sessionId)
            st.executeUpdate()
        }
    }

    private fun revoke(c: Connection, sessionId: UUID, userId: UUID, reason: RevokeReason, now: Instant): Boolean =
        c.prepareStatement(
            """
            UPDATE auth_sessions SET revoked_at = ?, revoke_reason = ?
            WHERE id = ? AND user_id = ? AND revoked_at IS NULL
            """.trimIndent(),
        ).use { st ->
            st.setTimestamp(1, Timestamp.from(now))
            st.setString(2, reason.db)
            st.setObject(3, sessionId)
            st.setObject(4, userId)
            st.executeUpdate() == 1
        }

    companion object {
        private val log = LoggerFactory.getLogger(SessionStore::class.java)

        fun normaliseUserAgent(userAgent: String?): String? =
            userAgent?.trim()?.takeIf { it.isNotEmpty() }?.take(AuthLimits.MAX_USER_AGENT_LENGTH)
    }
}
