package io.github.martinzitka.trailog.server.auth

import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource
import kotlin.math.min

/**
 * Progressive backoff on failed sign-ins, per username (ADR 0029). Kept in the database so a
 * restart does not reset it. The key is a digest of the normalised username, so attempts against
 * accounts that do not exist leave no username behind.
 */
class LoginThrottle(private val dataSource: DataSource) {

    /** When the username is locked until, or null if an attempt may proceed now. */
    fun lockedUntil(username: String, now: Instant): Instant? =
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT locked_until FROM login_throttle WHERE key_hash = ?").use { st ->
                st.setBytes(1, key(username))
                st.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    rs.getTimestamp(1)?.toInstant()?.takeIf { it.isAfter(now) }
                }
            }
        }

    fun recordFailure(username: String, now: Instant) {
        dataSource.connection.use { c ->
            val failures = c.prepareStatement(
                """
                INSERT INTO login_throttle (key_hash, failures, updated_at) VALUES (?, 1, ?)
                ON CONFLICT (key_hash) DO UPDATE
                    SET failures = login_throttle.failures + 1, updated_at = EXCLUDED.updated_at
                RETURNING failures
                """.trimIndent(),
            ).use { st ->
                st.setBytes(1, key(username))
                st.setTimestamp(2, Timestamp.from(now))
                st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
            val lock = lockDuration(failures) ?: return
            c.prepareStatement("UPDATE login_throttle SET locked_until = ? WHERE key_hash = ?").use { st ->
                st.setTimestamp(1, Timestamp.from(now.plusSeconds(lock)))
                st.setBytes(2, key(username))
                st.executeUpdate()
            }
        }
    }

    fun recordSuccess(username: String) {
        dataSource.connection.use { c ->
            c.prepareStatement("DELETE FROM login_throttle WHERE key_hash = ?").use { st ->
                st.setBytes(1, key(username))
                st.executeUpdate()
            }
        }
    }

    companion object {
        const val FREE_FAILURES = 5
        const val FIRST_LOCK_SECONDS = 60L
        const val MAX_LOCK_SECONDS = 3_600L

        /** Lock length after [failures] consecutive failures, or null for no lock yet. */
        fun lockDuration(failures: Int): Long? {
            if (failures < FREE_FAILURES) return null
            val doublings = min(failures - FREE_FAILURES, 20)
            return min(FIRST_LOCK_SECONDS shl doublings, MAX_LOCK_SECONDS)
        }

        private fun key(username: String): ByteArray = Secrets.sha256("login:" + username.trim().lowercase())
    }
}
