package io.github.martinzitka.trailog.server.auth

import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** A freshly issued invite. [code] exists only in this object and the response that shows it. */
class IssuedInvite(val id: UUID, val code: String, val expiresAt: Instant) {
    override fun toString(): String = "IssuedInvite(id=$id, code=***, expiresAt=$expiresAt)"
}

data class InviteInfo(
    val id: UUID,
    val createdBy: UUID?,
    val createdAt: Instant,
    val expiresAt: Instant,
    val usedAt: Instant?,
)

/**
 * Single-use invite codes (ADR 0029). Only the code's SHA-256 is stored. Invites are an
 * instance-level resource that only admins manage; the route layer enforces that.
 */
class InviteRepository(private val dataSource: DataSource) {

    fun create(createdBy: UUID, now: Instant): IssuedInvite {
        val id = UUID.randomUUID()
        val code = Secrets.token(AuthLimits.INVITE_CODE_BYTES)
        val expiresAt = now.plus(AuthLimits.INVITE)
        dataSource.connection.use { c ->
            c.prepareStatement(
                "INSERT INTO invites (id, code_hash, created_by, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
            ).use { st ->
                st.setObject(1, id)
                st.setBytes(2, Secrets.sha256(code))
                st.setObject(3, createdBy)
                st.setTimestamp(4, Timestamp.from(now))
                st.setTimestamp(5, Timestamp.from(expiresAt))
                st.executeUpdate()
            }
        }
        return IssuedInvite(id, code, expiresAt)
    }

    fun list(): List<InviteInfo> =
        dataSource.connection.use { c ->
            c.prepareStatement(
                "SELECT id, created_by, created_at, expires_at, used_at FROM invites ORDER BY created_at, id",
            ).use { st ->
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                InviteInfo(
                                    id = rs.getObject("id", UUID::class.java),
                                    createdBy = rs.getObject("created_by", UUID::class.java),
                                    createdAt = rs.getTimestamp("created_at").toInstant(),
                                    expiresAt = rs.getTimestamp("expires_at").toInstant(),
                                    usedAt = rs.getTimestamp("used_at")?.toInstant(),
                                ),
                            )
                        }
                    }
                }
            }
        }

    fun delete(id: UUID): Boolean =
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM invites WHERE id = ?").use { st ->
                st.setObject(1, id)
                st.executeUpdate() == 1
            }
        }

    /**
     * Marks the invite with [code] used, if it is unused and unexpired, on the caller's
     * transaction, and returns its id; null if no such invite. The conditional UPDATE takes the
     * row lock, so of two concurrent redemptions the second re-reads `used_at` after the first
     * commits and matches nothing. [setUsedBy] records the new account once it exists.
     */
    fun redeem(connection: Connection, code: String, now: Instant): UUID? =
        connection.prepareStatement(
            """
            UPDATE invites SET used_at = ?
            WHERE code_hash = ? AND used_at IS NULL AND expires_at > ?
            RETURNING id
            """.trimIndent(),
        ).use { st ->
            st.setTimestamp(1, Timestamp.from(now))
            st.setBytes(2, Secrets.sha256(code))
            st.setTimestamp(3, Timestamp.from(now))
            st.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
        }

    fun setUsedBy(connection: Connection, inviteId: UUID, userId: UUID) {
        connection.prepareStatement("UPDATE invites SET used_by = ? WHERE id = ?").use { st ->
            st.setObject(1, userId)
            st.setObject(2, inviteId)
            st.executeUpdate()
        }
    }
}
