package io.github.martinzitka.trailog.server.auth

import io.github.martinzitka.trailog.server.db.transaction
import java.time.Clock
import java.util.UUID
import javax.sql.DataSource

sealed interface RegisterResult {
    class Registered(val user: User) : RegisterResult
    data object InvalidInvite : RegisterResult
    data object UsernameTaken : RegisterResult
}

sealed interface PasswordChangeResult {
    data object Changed : PasswordChangeResult
    data object WrongPassword : PasswordChangeResult
    class Rejected(val reason: String) : PasswordChangeResult
}

/**
 * Password sign-in, invite registration and password change (ADR 0029). Blocking: Argon2 and
 * JDBC both are, so callers run this off the request thread.
 */
class PasswordAuth(
    private val dataSource: DataSource,
    private val users: UserRepository,
    private val invites: InviteRepository,
    private val sessions: SessionStore,
    private val throttle: LoginThrottle,
    private val hasher: PasswordHasher,
    private val clock: Clock,
) {
    /**
     * The user if [password] is theirs, else null. Unknown user, wrong password, disabled account,
     * no password set, and a locked username are indistinguishable to the caller. A locked
     * username is refused before Argon2 runs; every other refusal costs one Argon2 verification.
     */
    fun authenticate(username: String, password: String): User? {
        val now = clock.instant()
        if (username.length > MAX_USERNAME_INPUT || password.length > PasswordPolicy.MAX_LENGTH) return null
        if (throttle.lockedUntil(username, now) != null) return null

        val user = users.findByUsername(username)
        val hash = user?.passwordHash
        val ok = if (hash == null) hasher.verifyDummy(password) else hasher.verify(password, hash)
        if (!ok || user == null || user.disabled) {
            throttle.recordFailure(username, now)
            return null
        }
        throttle.recordSuccess(username)
        if (hasher.needsRehash(hash!!)) users.setPassword(user.id, hasher.hash(password), now)
        return user
    }

    /**
     * Creates a password account from an invite. The invite is consumed and the user inserted in
     * one transaction: if the username is taken, the invite stays unused. The invite is checked
     * first, so someone without a valid code learns nothing about which usernames exist.
     */
    fun register(inviteCode: String, username: String, password: String): RegisterResult {
        val now = clock.instant()
        val hash = hasher.hash(password)
        return try {
            dataSource.transaction { c ->
                val inviteId = invites.redeem(c, inviteCode, now) ?: throw InvalidInvite()
                val user = users.create(c, username, hash)
                invites.setUsedBy(c, inviteId, user.id)
                RegisterResult.Registered(user)
            }
        } catch (_: InvalidInvite) {
            RegisterResult.InvalidInvite
        } catch (_: UsernameTakenException) {
            RegisterResult.UsernameTaken
        }
    }

    /**
     * Changes [userId]'s password after checking the current one, then revokes every session but
     * [currentSession]. Wrong attempts count towards the same per-username backoff as sign-in, so
     * a stolen access token cannot be used to guess the password quickly.
     */
    fun changePassword(userId: UUID, currentSession: UUID, current: String, new: String): PasswordChangeResult {
        val now = clock.instant()
        val user = users.findById(userId) ?: return PasswordChangeResult.WrongPassword
        val hash = user.passwordHash
        if (hash == null || current.length > PasswordPolicy.MAX_LENGTH) return PasswordChangeResult.WrongPassword
        if (throttle.lockedUntil(user.username, now) != null) return PasswordChangeResult.WrongPassword
        if (!hasher.verify(current, hash)) {
            throttle.recordFailure(user.username, now)
            return PasswordChangeResult.WrongPassword
        }
        PasswordPolicy.problem(new)?.let { return PasswordChangeResult.Rejected(it) }
        users.setPassword(userId, hasher.hash(new), now)
        sessions.revokeOthers(userId, currentSession, RevokeReason.PASSWORD_CHANGED, now)
        return PasswordChangeResult.Changed
    }

    private class InvalidInvite : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    companion object {
        /** Longer than any valid username; a longer input is refused without a lookup. */
        const val MAX_USERNAME_INPUT = 64
    }
}
