package io.github.martinzitka.trailog.server.auth.oidc

import io.github.martinzitka.trailog.server.auth.ClientType
import io.github.martinzitka.trailog.server.auth.Secrets
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** A sign-in waiting for the provider's callback. Not a data class: no toString of secrets. */
class PendingSignIn(
    val nonce: String,
    /** The PKCE verifier for the provider leg; the provider got its challenge. */
    val codeVerifier: String,
    val clientType: ClientType,
    val redirectUri: String,
    val clientState: String?,
    /** The client's PKCE challenge, carried over to the login code. */
    val codeChallenge: String,
)

/** A redeemed login code: who it was for, and the binding the exchange must satisfy. */
class RedeemedLoginCode(val userId: UUID, val clientType: ClientType, val codeChallenge: String)

/**
 * `oidc_states` and `oidc_login_codes` (V3, ADR 0030). Both are single use: reading one deletes
 * it in the same statement (`DELETE ... RETURNING`), so two concurrent callbacks or exchanges with
 * one value cannot both succeed. Expired rows are purged whenever a new one is written.
 */
class OidcStore(private val dataSource: DataSource) {

    /** Stores [pending] under a fresh state value and returns that value. */
    fun saveState(pending: PendingSignIn, now: Instant, lifetime: Duration): String {
        val state = Secrets.token(OidcLimits.RANDOM_BYTES)
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM oidc_states WHERE expires_at <= ?").use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.executeUpdate()
            }
            c.prepareStatement(
                """
                INSERT INTO oidc_states
                    (state_hash, nonce, code_verifier, client_type, redirect_uri, client_state, code_challenge, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { st ->
                st.setBytes(1, Secrets.sha256(state))
                st.setString(2, pending.nonce)
                st.setString(3, pending.codeVerifier)
                st.setString(4, pending.clientType.db)
                st.setString(5, pending.redirectUri)
                st.setString(6, pending.clientState)
                st.setString(7, pending.codeChallenge)
                st.setTimestamp(8, Timestamp.from(now))
                st.setTimestamp(9, Timestamp.from(now.plus(lifetime)))
                st.executeUpdate()
            }
        }
        return state
    }

    /** Takes the sign-in started with [state], if it exists and has not expired. Single use. */
    fun consumeState(state: String, now: Instant): PendingSignIn? =
        dataSource.connection.use { c ->
            c.prepareStatement(
                """
                DELETE FROM oidc_states WHERE state_hash = ?
                RETURNING nonce, code_verifier, client_type, redirect_uri, client_state, code_challenge, expires_at
                """.trimIndent(),
            ).use { st ->
                st.setBytes(1, Secrets.sha256(state))
                st.executeQuery().use { rs ->
                    if (!rs.next() || !rs.getTimestamp("expires_at").toInstant().isAfter(now)) return null
                    PendingSignIn(
                        nonce = rs.getString("nonce"),
                        codeVerifier = rs.getString("code_verifier"),
                        clientType = ClientType.of(rs.getString("client_type")),
                        redirectUri = rs.getString("redirect_uri"),
                        clientState = rs.getString("client_state"),
                        codeChallenge = rs.getString("code_challenge"),
                    )
                }
            }
        }

    /** Mints a login code for [userId], bound to [clientType] and [codeChallenge]. */
    fun issueLoginCode(userId: UUID, clientType: ClientType, codeChallenge: String, now: Instant, lifetime: Duration): String {
        val code = Secrets.token(OidcLimits.RANDOM_BYTES)
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM oidc_login_codes WHERE expires_at <= ?").use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.executeUpdate()
            }
            c.prepareStatement(
                """
                INSERT INTO oidc_login_codes (code_hash, user_id, client_type, code_challenge, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { st ->
                st.setBytes(1, Secrets.sha256(code))
                st.setObject(2, userId)
                st.setString(3, clientType.db)
                st.setString(4, codeChallenge)
                st.setTimestamp(5, Timestamp.from(now))
                st.setTimestamp(6, Timestamp.from(now.plus(lifetime)))
                st.executeUpdate()
            }
        }
        return code
    }

    /**
     * Takes a login code, if it exists and has not expired. Single use: the code is gone after
     * this whether or not the caller then accepts the binding, so a wrong verifier burns it.
     */
    fun consumeLoginCode(code: String, now: Instant): RedeemedLoginCode? =
        dataSource.connection.use { c ->
            c.prepareStatement(
                "DELETE FROM oidc_login_codes WHERE code_hash = ? RETURNING user_id, client_type, code_challenge, expires_at",
            ).use { st ->
                st.setBytes(1, Secrets.sha256(code))
                st.executeQuery().use { rs ->
                    if (!rs.next() || !rs.getTimestamp("expires_at").toInstant().isAfter(now)) return null
                    RedeemedLoginCode(
                        userId = rs.getObject("user_id", UUID::class.java),
                        clientType = ClientType.of(rs.getString("client_type")),
                        codeChallenge = rs.getString("code_challenge"),
                    )
                }
            }
        }
}
