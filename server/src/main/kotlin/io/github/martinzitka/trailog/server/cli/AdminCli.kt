package io.github.martinzitka.trailog.server.cli

import io.github.martinzitka.trailog.server.auth.PasswordHasher
import io.github.martinzitka.trailog.server.auth.PasswordPolicy
import io.github.martinzitka.trailog.server.auth.Role
import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.auth.User
import io.github.martinzitka.trailog.server.auth.UserRepository
import io.github.martinzitka.trailog.server.auth.UsernameTakenException
import io.github.martinzitka.trailog.server.config.OidcConfig
import io.github.martinzitka.trailog.server.db.transaction
import java.io.PrintStream
import java.sql.Connection
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource

/**
 * The administration commands (ADR 0029, "Accounts"): the only way to create the first account,
 * and the break-glass path when nobody can sign in. Runs against an already migrated database.
 *
 * Everything it touches is injected, so tests drive it without a terminal and without exiting
 * the JVM. Output is for a person at a shell; a password is never written to [out] or [err].
 */
class AdminCli(
    private val dataSource: DataSource,
    private val password: PasswordInput,
    private val out: PrintStream,
    private val err: PrintStream,
    private val clock: Clock = Clock.systemUTC(),
    private val hasher: PasswordHasher = PasswordHasher(),
) {
    private val users = UserRepository(dataSource)

    /** Runs a database command and returns the exit code: 0 success, 1 failure. */
    fun run(command: Command): Int =
        try {
            when (command) {
                is Command.CreateUser -> createUser(command)
                is Command.SetPassword -> setPassword(command)
                is Command.CreateInvite -> createInvite(command)
                is Command.DisableUser -> disableUser(command)
                is Command.EnableUser -> enableUser(command)
                is Command.LinkIdentity -> linkIdentity(command)
                Command.Serve, Command.Help -> throw IllegalArgumentException("not an admin command: $command")
            }
            EXIT_OK
        } catch (e: CliException) {
            err.println("error: ${e.message}")
            EXIT_FAILURE
        }

    private fun createUser(c: Command.CreateUser) {
        if (!UserRepository.isValidUsername(c.username)) {
            throw CliException("invalid username: use 1 to 64 letters, digits, '.', '_' or '-'")
        }
        if (c.displayName != null && c.displayName.length !in 1..MAX_DISPLAY_NAME) {
            throw CliException("the display name must be 1 to $MAX_DISPLAY_NAME characters")
        }
        if (users.findByUsername(c.username) != null) throw taken(c.username)
        val hash = if (c.noPassword) null else newPasswordHash()
        val role = if (c.admin) Role.ADMIN else Role.USER
        val user = try {
            users.create(c.username, hash, role, c.displayName)
        } catch (_: UsernameTakenException) {
            throw taken(c.username)
        }
        out.println(
            "Created ${role.db} '${user.username}'" +
                if (c.noPassword) " with no password; it can sign in only through an identity provider." else ".",
        )
    }

    private fun setPassword(c: Command.SetPassword) {
        val user = existing(c.username)
        val hash = newPasswordHash()
        val now = clock.instant()
        // One transaction: a new password with the old sessions still live is not a state to leave.
        val revoked = dataSource.transaction { tx ->
            users.setPassword(tx, user.id, hash, now)
            revokeSessions(tx, user.id, "password_changed", now)
        }
        out.println("Password set for '${user.username}'. Signed out of $revoked ${sessions(revoked)}.")
        if (user.disabled) out.println("Note: '${user.username}' is disabled; run enable-user to allow sign-in.")
    }

    private fun createInvite(c: Command.CreateInvite) {
        val now = clock.instant()
        val expires = now.plus(Duration.ofDays(c.days.toLong()))
        val code = Secrets.token(INVITE_BYTES)
        insertInvite(Secrets.sha256(code), now, expires)
        out.println("Invite code, single use, valid until ${expires.truncatedTo(ChronoUnit.SECONDS)}.")
        out.println("It is shown only this once:")
        out.println(code)
    }

    private fun disableUser(c: Command.DisableUser) {
        val user = existing(c.username)
        val now = clock.instant()
        val revoked = dataSource.transaction { tx ->
            if (!user.disabled) users.setDisabled(tx, user.id, true, now)
            revokeSessions(tx, user.id, "disabled", now)
        }
        val state = if (user.disabled) "was already disabled" else "disabled"
        out.println("'${user.username}' $state. Signed out of $revoked ${sessions(revoked)}.")
    }

    private fun enableUser(c: Command.EnableUser) {
        val user = existing(c.username)
        if (!user.disabled) {
            out.println("'${user.username}' is not disabled; nothing to do.")
            return
        }
        users.setDisabled(user.id, false, clock.instant())
        out.println("'${user.username}' enabled.")
    }

    private fun linkIdentity(c: Command.LinkIdentity) {
        if (!OidcConfig.isIssuer(c.issuer)) throw CliException("the issuer must be an https URL, exactly as TRAILOG_OIDC_ISSUER")
        if (c.subject.isBlank() || c.subject.length > MAX_SUBJECT) {
            throw CliException("the subject must be 1 to $MAX_SUBJECT characters")
        }
        val user = existing(c.username)
        val linkedTo = dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                INSERT INTO user_identities (user_id, issuer, subject, created_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (issuer, subject) DO NOTHING
                """.trimIndent(),
            ).use { st ->
                st.setObject(1, user.id)
                st.setString(2, c.issuer)
                st.setString(3, c.subject)
                st.setTimestamp(4, Timestamp.from(clock.instant()))
                st.executeUpdate()
            }
            conn.prepareStatement(
                "SELECT u.username FROM user_identities i JOIN users u ON u.id = i.user_id WHERE i.issuer = ? AND i.subject = ?",
            ).use { st ->
                st.setString(1, c.issuer)
                st.setString(2, c.subject)
                st.executeQuery().use { rs -> rs.next(); rs.getString(1) }
            }
        }
        if (!linkedTo.equals(user.username, ignoreCase = true)) {
            throw CliException("that identity is already linked to '$linkedTo'")
        }
        out.println("'${user.username}' can now sign in through the identity provider as subject ${c.subject}.")
    }

    private fun existing(username: String): User =
        users.findByUsername(username) ?: throw CliException("no user named '$username'")

    private fun taken(username: String) = CliException("the username '$username' is already taken")

    /** Reads, checks and hashes a password. The plaintext lives only inside this function. */
    private fun newPasswordHash(): String {
        val plain = password.read()
        PasswordPolicy.problem(plain)?.let { throw CliException(describe(it)) }
        return hasher.hash(plain)
    }

    private fun describe(problem: String): String = when (problem) {
        "password_too_short" -> "the password is too short: use at least ${PasswordPolicy.MIN_LENGTH} characters"
        "password_too_long" -> "the password is too long: use at most ${PasswordPolicy.MAX_LENGTH} characters"
        "password_blank" -> "the password is only whitespace"
        else -> "the password is not acceptable ($problem)"
    }

    /** Ends every live session of [userId], which kills its refresh tokens and access tokens. */
    private fun revokeSessions(c: Connection, userId: UUID, reason: String, now: Instant): Int =
        c.prepareStatement(
                "UPDATE auth_sessions SET revoked_at = ?, revoke_reason = ? WHERE user_id = ? AND revoked_at IS NULL",
            ).use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.setString(2, reason)
                st.setObject(3, userId)
                st.executeUpdate()
            }

    /**
     * Stores a new invite with no creator (the CLI is not a user). Deliberately local to the CLI:
     * listing, revoking and redeeming invites over HTTP belong to the auth routes, which own the
     * rest of the invite lifecycle.
     */
    private fun insertInvite(codeHash: ByteArray, now: Instant, expires: Instant) {
        dataSource.connection.use { c ->
            c.prepareStatement(
                "INSERT INTO invites (id, code_hash, created_by, created_at, expires_at) VALUES (?, ?, NULL, ?, ?)",
            ).use { st ->
                st.setObject(1, UUID.randomUUID())
                st.setBytes(2, codeHash)
                st.setTimestamp(3, Timestamp.from(now))
                st.setTimestamp(4, Timestamp.from(expires))
                st.executeUpdate()
            }
        }
    }

    private fun sessions(n: Int) = if (n == 1) "session" else "sessions"

    companion object {
        const val EXIT_OK = 0
        const val EXIT_FAILURE = 1
        const val EXIT_USAGE = 2

        /** 128 bits, as ADR 0029 specifies for invite codes. */
        private const val INVITE_BYTES = 16
        private const val MAX_DISPLAY_NAME = 128

        /** OIDC Core 1.0, section 2: `sub` is at most 255 ASCII characters. */
        private const val MAX_SUBJECT = 255
    }
}
