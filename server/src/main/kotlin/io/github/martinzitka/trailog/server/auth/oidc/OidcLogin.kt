package io.github.martinzitka.trailog.server.auth.oidc

import io.github.martinzitka.trailog.server.auth.ClientType
import io.github.martinzitka.trailog.server.auth.Role
import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.auth.UserRepository
import io.github.martinzitka.trailog.server.auth.UsernameTakenException
import io.github.martinzitka.trailog.server.config.OidcConfig
import io.github.martinzitka.trailog.server.db.transaction
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.sql.Timestamp
import java.text.Normalizer
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

/** Every lifetime and limit of ADR 0030, in one place. */
object OidcLimits {
    /** How long a user may take at the identity provider. */
    val STATE: Duration = Duration.ofMinutes(10)

    /** How long the client has to exchange its login code. */
    val LOGIN_CODE: Duration = Duration.ofSeconds(60)

    /** Random bytes in state, nonce, the provider-leg PKCE verifier and login codes (256 bits). */
    const val RANDOM_BYTES = 32

    /** Longest accepted authorization code from the provider. */
    const val MAX_PROVIDER_CODE = 2048

    /** Longest accepted web redirect URI. */
    const val MAX_REDIRECT_URI = 512
}

/** Stable error codes the callback sends to the client's redirect URI. */
enum class OidcError(val code: String) {
    ACCESS_DENIED("access_denied"),
    IDP_ERROR("idp_error"),
    NOT_IN_GROUP("not_in_group"),
    ACCOUNT_DISABLED("account_disabled"),
    INVALID_REQUEST("invalid_request"),
}

/** A validated `/oidc/start` request. */
class StartRequest(
    val clientType: ClientType,
    val redirectUri: String,
    val codeChallenge: String,
    val clientState: String?,
)

sealed interface CallbackResult {
    /** Send the user agent to [location]: the client's redirect URI, with a code or an error. */
    class Redirect(val location: String) : CallbackResult

    /** The state is unknown, expired or used: there is nowhere safe to redirect to. */
    data object InvalidState : CallbackResult
}

/**
 * Sign-in through the identity provider, brokered by the server (ADR 0030):
 *
 * 1. [start]: the client sends its redirect URI and a PKCE challenge; the server remembers them
 *    under a fresh state and sends the user agent to the provider with its own nonce and PKCE.
 * 2. [callback]: the provider sends the user agent back; the server redeems the provider's code,
 *    validates the ID token, finds or creates the user by `(issuer, subject)`, and redirects to the
 *    client with a one-time login code.
 * 3. [exchange]: the client trades the login code and its PKCE verifier for a Trailog session.
 *
 * Accounts are linked by issuer and subject only, never by email or username: those are
 * attributes the provider's users may be able to change, and matching on them would let one
 * person take over another's account.
 */
class OidcLogin(
    private val config: OidcConfig,
    private val provider: OidcProvider,
    private val store: OidcStore,
    private val users: UserRepository,
    private val dataSource: DataSource,
    publicUrl: String,
    webOrigins: Set<String>,
    private val clock: Clock,
) {
    /** The redirect URI registered at the provider. */
    val callbackUri: URI = URI("$publicUrl$CALLBACK_PATH")

    val displayName: String get() = config.displayName

    private val webOrigins: Set<String> = webOrigins.map { it.lowercase() }.toSet()

    /**
     * Validates the client's parameters. Null means a 400: nothing about a bad request is
     * redirected anywhere, since the redirect URI itself may be the bad part.
     */
    fun parseStart(
        clientType: String?,
        redirectUri: String?,
        codeChallenge: String?,
        codeChallengeMethod: String?,
        clientState: String?,
    ): StartRequest? {
        val type = when (clientType) {
            "mobile" -> ClientType.MOBILE
            "web" -> ClientType.WEB
            else -> return null
        }
        if (redirectUri == null || !isAllowedRedirect(type, redirectUri)) return null
        if (codeChallengeMethod != "S256") return null
        if (codeChallenge == null || !CHALLENGE.matches(codeChallenge)) return null
        if (clientState != null && !CLIENT_STATE.matches(clientState)) return null
        return StartRequest(type, redirectUri, codeChallenge, clientState)
    }

    internal fun isAllowedRedirect(clientType: ClientType, redirectUri: String): Boolean =
        when (clientType) {
            ClientType.MOBILE -> redirectUri in MOBILE_REDIRECTS
            ClientType.WEB -> {
                val uri = runCatching { URI(redirectUri) }.getOrNull()
                redirectUri.length <= OidcLimits.MAX_REDIRECT_URI &&
                    uri != null &&
                    uri.scheme?.lowercase() in setOf("https", "http") &&
                    uri.host != null &&
                    uri.rawUserInfo == null &&
                    uri.rawFragment == null &&
                    origin(uri) in webOrigins
            }
        }

    /**
     * Records the sign-in and returns the provider URL to redirect to.
     *
     * @throws IdpUnavailableException if the provider's discovery document cannot be loaded
     */
    fun start(request: StartRequest): URI {
        provider.ensureAvailable()
        val nonce = Secrets.token(OidcLimits.RANDOM_BYTES)
        val verifier = Secrets.token(OidcLimits.RANDOM_BYTES)
        val pending = PendingSignIn(
            nonce = nonce,
            codeVerifier = verifier,
            clientType = request.clientType,
            redirectUri = request.redirectUri,
            clientState = request.clientState,
            codeChallenge = request.codeChallenge,
        )
        val state = store.saveState(pending, clock.instant(), OidcLimits.STATE)
        return provider.authorizationUri(state, nonce, verifier, callbackUri)
    }

    fun callback(code: String?, state: String?, error: String?): CallbackResult {
        if (state.isNullOrEmpty() || state.length > MAX_STATE) return CallbackResult.InvalidState
        val pending = store.consumeState(state, clock.instant()) ?: return CallbackResult.InvalidState

        fun fail(e: OidcError): CallbackResult {
            log.warn("Identity provider sign-in refused: {}", e.code)
            return CallbackResult.Redirect(clientRedirect(pending, "error" to e.code))
        }

        if (error != null) {
            return fail(if (error == "access_denied") OidcError.ACCESS_DENIED else OidcError.IDP_ERROR)
        }
        if (code.isNullOrEmpty() || code.length > OidcLimits.MAX_PROVIDER_CODE) return fail(OidcError.INVALID_REQUEST)

        val identity = try {
            provider.redeem(code, pending.codeVerifier, pending.nonce, callbackUri, needGroups = config.requiredGroup != null)
        } catch (_: IdpFailureException) {
            return fail(OidcError.IDP_ERROR)
        } catch (_: IdpUnavailableException) {
            return fail(OidcError.IDP_ERROR)
        }

        if (config.requiredGroup != null && config.requiredGroup !in identity.groups.orEmpty()) {
            return fail(OidcError.NOT_IN_GROUP)
        }

        val userId = when (val linked = findOrCreate(identity)) {
            Linked.Disabled -> return fail(OidcError.ACCOUNT_DISABLED)
            is Linked.Existing -> linked.userId.also { log.info("User {} signed in through the identity provider", it) }
            is Linked.Created -> linked.userId.also {
                log.info("User {} created on first sign-in through the identity provider", it)
            }
        }
        val loginCode = store.issueLoginCode(userId, pending.clientType, pending.codeChallenge, clock.instant(), OidcLimits.LOGIN_CODE)
        return CallbackResult.Redirect(clientRedirect(pending, "code" to loginCode))
    }

    /**
     * Redeems a login code. Returns the user to start a session for, or null if the code is
     * unknown, used, expired, minted for another client type, the verifier does not match the
     * challenge given at the start, or the user has since been disabled.
     */
    fun exchange(code: String, codeVerifier: String, clientType: ClientType): UUID? {
        if (code.isEmpty() || code.length > MAX_LOGIN_CODE || !VERIFIER.matches(codeVerifier)) return null
        val redeemed = store.consumeLoginCode(code, clock.instant()) ?: return null
        val challengeMatches = MessageDigest.isEqual(
            s256(codeVerifier).toByteArray(Charsets.US_ASCII),
            redeemed.codeChallenge.toByteArray(Charsets.US_ASCII),
        )
        if (!challengeMatches || redeemed.clientType != clientType) return null
        val user = users.findById(redeemed.userId) ?: return null
        return user.id.takeUnless { user.disabled }
    }

    private sealed interface Linked {
        class Existing(val userId: UUID) : Linked
        class Created(val userId: UUID) : Linked
        data object Disabled : Linked
    }

    /**
     * The user linked to [identity], or a new one. One transaction; a concurrent first sign-in of
     * the same subject, or a concurrent claim of the same username, violates a unique key, and the
     * whole thing is retried, which then finds the link or the next free name.
     */
    private fun findOrCreate(identity: OidcIdentity): Linked {
        var attempt = 0
        while (true) {
            try {
                return dataSource.transaction { c -> findOrCreate(c, identity) }
            } catch (e: Exception) {
                val unique = e is UsernameTakenException || (e is SQLException && e.sqlState == UNIQUE_VIOLATION)
                if (!unique || ++attempt >= MAX_ATTEMPTS) throw e
            }
        }
    }

    private fun findOrCreate(c: Connection, identity: OidcIdentity): Linked {
        val now = clock.instant()
        val existing = c.prepareStatement(
            """
            SELECT u.id, u.disabled_at FROM user_identities i JOIN users u ON u.id = i.user_id
            WHERE i.issuer = ? AND i.subject = ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, identity.issuer)
            st.setString(2, identity.subject)
            st.executeQuery().use { rs ->
                if (rs.next()) rs.getObject("id", UUID::class.java) to (rs.getTimestamp("disabled_at") != null) else null
            }
        }
        if (existing != null) {
            val (userId, disabled) = existing
            if (disabled) return Linked.Disabled
            c.prepareStatement("UPDATE user_identities SET last_login_at = ? WHERE issuer = ? AND subject = ?").use { st ->
                st.setTimestamp(1, Timestamp.from(now))
                st.setString(2, identity.issuer)
                st.setString(3, identity.subject)
                st.executeUpdate()
            }
            return Linked.Existing(userId)
        }

        val username = freeUsername(c, baseUsername(identity.preferredUsername, identity.name))
        val user = users.create(c, username, passwordHash = null, role = Role.USER, displayName = displayName(identity.name))
        c.prepareStatement(
            "INSERT INTO user_identities (user_id, issuer, subject, created_at, last_login_at) VALUES (?, ?, ?, ?, ?)",
        ).use { st ->
            st.setObject(1, user.id)
            st.setString(2, identity.issuer)
            st.setString(3, identity.subject)
            st.setTimestamp(4, Timestamp.from(now))
            st.setTimestamp(5, Timestamp.from(now))
            st.executeUpdate()
        }
        return Linked.Created(user.id)
    }

    /** [base], or `base-2`, `base-3`, … : the first that no account holds, compared case-insensitively. */
    private fun freeUsername(c: Connection, base: String): String {
        c.prepareStatement("SELECT 1 FROM users WHERE lower(username) = lower(?)").use { st ->
            for (n in 1..MAX_SUFFIX) {
                val candidate = if (n == 1) base else withSuffix(base, n)
                st.setString(1, candidate)
                val taken = st.executeQuery().use { it.next() }
                if (!taken) return candidate
            }
        }
        // Thousands of collisions on one name: stop counting and take a random one.
        return base.take(MAX_USERNAME - 9) + "-" + UUID.randomUUID().toString().take(8)
    }

    private fun clientRedirect(pending: PendingSignIn, result: Pair<String, String>): String {
        val params = buildList {
            add(result)
            pending.clientState?.let { add("state" to it) }
        }
        val separator = if ('?' in pending.redirectUri) '&' else '?'
        return pending.redirectUri + separator + params.joinToString("&") { (k, v) -> "$k=${urlEncode(v)}" }
    }

    companion object {
        private val log = LoggerFactory.getLogger(OidcLogin::class.java)

        const val CALLBACK_PATH = "/api/v1/auth/oidc/callback"

        /**
         * The Android app's redirect URIs: the release application id and the debug build's,
         * which carries the `.debug` suffix (CLAUDE.md, Identity).
         */
        val MOBILE_REDIRECTS = setOf(
            "io.github.martinzitka.trailog:/oauth2redirect",
            "io.github.martinzitka.trailog.debug:/oauth2redirect",
        )

        /** S256 of a 32-byte digest, base64url without padding, is always 43 characters. */
        private val CHALLENGE = Regex("^[A-Za-z0-9_-]{43}$")

        /** RFC 7636 section 4.1. */
        private val VERIFIER = Regex("^[A-Za-z0-9._~-]{43,128}$")

        /** The client's own state is echoed back; unreserved characters only, so it needs no escaping. */
        private val CLIENT_STATE = Regex("^[A-Za-z0-9._~-]{1,128}$")

        private const val MAX_STATE = 128
        private const val MAX_LOGIN_CODE = 128
        private const val MAX_SUFFIX = 1000
        private const val MAX_ATTEMPTS = 3
        private const val MAX_USERNAME = 64
        private const val MAX_DISPLAY_NAME = 128
        private const val UNIQUE_VIOLATION = "23505"

        internal fun s256(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        /**
         * A username for a new account: the provider's `preferred_username`, else `name`, reduced
         * to the characters usernames allow (letters lose their accents; anything else becomes
         * `-`), else `user`.
         */
        internal fun baseUsername(preferredUsername: String?, name: String?): String =
            listOfNotNull(preferredUsername, name).firstNotNullOfOrNull(::sanitiseUsername) ?: "user"

        internal fun sanitiseUsername(raw: String): String? {
            val unaccented = Normalizer.normalize(raw, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            return unaccented
                .replace(Regex("[^A-Za-z0-9._-]+"), "-")
                .trim('-')
                .take(MAX_USERNAME)
                .trimEnd('-')
                .takeIf { it.isNotEmpty() && UserRepository.isValidUsername(it) }
        }

        internal fun withSuffix(base: String, n: Int): String {
            val suffix = "-$n"
            return base.take(MAX_USERNAME - suffix.length) + suffix
        }

        private fun displayName(name: String?): String? {
            val trimmed = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val count = trimmed.codePointCount(0, trimmed.length)
            return if (count <= MAX_DISPLAY_NAME) trimmed else trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_DISPLAY_NAME))
        }

        private fun origin(uri: URI): String =
            "${uri.scheme.lowercase()}://${uri.host.lowercase()}" + if (uri.port != -1) ":${uri.port}" else ""

        private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
    }
}
