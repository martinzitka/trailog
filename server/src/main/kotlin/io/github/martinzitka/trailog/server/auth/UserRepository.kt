package io.github.martinzitka.trailog.server.auth

import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

enum class Role(val db: String) {
    USER("user"),
    ADMIN("admin"),
    ;

    companion object {
        fun of(db: String): Role = entries.first { it.db == db }
    }
}

/** A user as auth sees it. [passwordHash] is null for identity-provider-only accounts. */
data class User(
    val id: UUID,
    val username: String,
    val displayName: String?,
    val role: Role,
    val passwordHash: String?,
    val disabled: Boolean,
) {
    override fun toString(): String = "User(id=$id, role=$role, disabled=$disabled)"
}

class UsernameTakenException : RuntimeException("username taken")

/**
 * Accounts. Usernames are 1–64 characters of letters, digits and `._-`, compared
 * case-insensitively.
 */
class UserRepository(private val dataSource: DataSource) {

    fun create(
        username: String,
        passwordHash: String?,
        role: Role = Role.USER,
        displayName: String? = null,
        id: UUID = UUID.randomUUID(),
    ): User = dataSource.connection.use { c -> create(c, username, passwordHash, role, displayName, id) }

    /** [create] on the caller's [connection], so it can share a transaction (invite redemption). */
    fun create(
        connection: Connection,
        username: String,
        passwordHash: String?,
        role: Role = Role.USER,
        displayName: String? = null,
        id: UUID = UUID.randomUUID(),
    ): User {
        require(isValidUsername(username)) { "invalid username" }
        try {
            connection.prepareStatement(
                "INSERT INTO users (id, username, display_name, role, password_hash) VALUES (?, ?, ?, ?, ?)",
            ).use { st ->
                st.setObject(1, id)
                st.setString(2, username)
                st.setString(3, displayName)
                st.setString(4, role.db)
                st.setString(5, passwordHash)
                st.executeUpdate()
            }
        } catch (e: SQLException) {
            if (e.sqlState == UNIQUE_VIOLATION) throw UsernameTakenException()
            throw e
        }
        return User(id, username, displayName, role, passwordHash, disabled = false)
    }

    fun findById(id: UUID): User? = queryOne("SELECT $COLUMNS FROM users WHERE id = ?") { it.setObject(1, id) }

    fun findByUsername(username: String): User? =
        queryOne("SELECT $COLUMNS FROM users WHERE lower(username) = lower(?)") { it.setString(1, username.trim()) }

    fun setPassword(id: UUID, passwordHash: String?, now: Instant): Boolean =
        dataSource.connection.use { c -> setPassword(c, id, passwordHash, now) }

    /** As [setPassword], on the caller's [connection] so it can share a transaction. */
    fun setPassword(connection: Connection, id: UUID, passwordHash: String?, now: Instant): Boolean =
        connection.let { c ->
            c.prepareStatement("UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ?").use { st ->
                st.setString(1, passwordHash)
                st.setTimestamp(2, Timestamp.from(now))
                st.setObject(3, id)
                st.executeUpdate() == 1
            }
        }

    fun setDisabled(id: UUID, disabled: Boolean, now: Instant): Boolean =
        dataSource.connection.use { c -> setDisabled(c, id, disabled, now) }

    /** As [setDisabled], on the caller's [connection] so it can share a transaction. */
    fun setDisabled(connection: Connection, id: UUID, disabled: Boolean, now: Instant): Boolean =
        connection.let { c ->
            c.prepareStatement("UPDATE users SET disabled_at = ?, updated_at = ? WHERE id = ?").use { st ->
                st.setTimestamp(1, if (disabled) Timestamp.from(now) else null)
                st.setTimestamp(2, Timestamp.from(now))
                st.setObject(3, id)
                st.executeUpdate() == 1
            }
        }

    private fun queryOne(sql: String, bind: (java.sql.PreparedStatement) -> Unit): User? =
        dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st ->
                bind(st)
                st.executeQuery().use { rs -> if (rs.next()) rs.toUser() else null }
            }
        }

    private fun ResultSet.toUser() = User(
        id = getObject("id", UUID::class.java),
        username = getString("username"),
        displayName = getString("display_name"),
        role = Role.of(getString("role")),
        passwordHash = getString("password_hash"),
        disabled = getTimestamp("disabled_at") != null,
    )

    companion object {
        private const val COLUMNS = "id, username, display_name, role, password_hash, disabled_at"
        private const val UNIQUE_VIOLATION = "23505"
        private val USERNAME = Regex("^[A-Za-z0-9._-]{1,64}$")

        fun isValidUsername(username: String): Boolean = USERNAME.matches(username)
    }
}
