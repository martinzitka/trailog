package io.github.martinzitka.trailog.server.config

import io.github.martinzitka.trailog.server.http.TrustedProxies
import java.io.File

/**
 * Everything the server reads from its environment. There are no defaults for secrets and no
 * fallback credentials: a missing database password is a startup failure, not a guess.
 *
 * Any variable `X` may instead be given as `X_FILE`, a path whose contents are the value, so
 * Docker secrets work without putting a password in the environment.
 *
 * @property corsOrigins exact origins (scheme://host[:port]) allowed to call the API from a
 *   browser. Empty means no cross-origin access at all.
 * @property auth token signing and sign-in settings (ADR 0029).
 * @property trustedProxies reverse proxies whose `X-Forwarded-For` is believed (ADR 0037). None by
 *   default: the client's address is then the connection's.
 */
data class ServerConfig(
    val host: String,
    val port: Int,
    val database: DatabaseConfig,
    val corsOrigins: List<String>,
    val auth: AuthConfig,
    val trustedProxies: TrustedProxies = TrustedProxies.NONE,
) {
    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): ServerConfig {
            val reader = EnvReader(env)
            return ServerConfig(
                host = reader.optional("TRAILOG_HOST") ?: "0.0.0.0",
                port = reader.optional("TRAILOG_PORT")?.let { parsePort(it) } ?: 8080,
                database = DatabaseConfig.fromEnvironment(env),
                corsOrigins = reader.optional("TRAILOG_CORS_ORIGINS")
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.onEach { require(isOrigin(it)) { "TRAILOG_CORS_ORIGINS: not an origin: $it" } }
                    .orEmpty(),
                auth = AuthConfig.fromEnvironment(reader),
                trustedProxies = TrustedProxies.parse(reader.optional("TRAILOG_TRUSTED_PROXIES")),
            )
        }

        private fun parsePort(value: String): Int =
            value.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw IllegalArgumentException("TRAILOG_PORT: not a port: $value")

        internal fun isOrigin(value: String): Boolean =
            Regex("^https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?$").matches(value)
    }
}

/**
 * Authentication settings (ADR 0029).
 *
 * @property jwtSecret HMAC key for access tokens, at least [MIN_SECRET_BYTES] bytes. Required:
 *   there is no default and no generated fallback, because a key that changes on every restart
 *   would sign everyone out, and a default key would sign anyone in.
 * @property publicUrl the server's public origin, used as the tokens' `iss` and `aud`.
 * @property passwordLogin whether username-and-password sign-in (and invite registration, which
 *   creates a password account) is offered. Turned off once an identity provider is in use.
 * @property oidc sign-in through an OpenID Connect identity provider (ADR 0030), or null when
 *   none is configured. Independent of [passwordLogin]: either, both or neither may be on.
 */
class AuthConfig(
    val jwtSecret: ByteArray,
    val publicUrl: String,
    val passwordLogin: Boolean,
    val oidc: OidcConfig? = null,
) {
    init {
        require(jwtSecret.size >= MIN_SECRET_BYTES) {
            "TRAILOG_JWT_SECRET must be at least $MIN_SECRET_BYTES bytes"
        }
        require(ServerConfig.isOrigin(publicUrl)) { "TRAILOG_PUBLIC_URL: not an origin: $publicUrl" }
    }

    override fun toString(): String =
        "AuthConfig(jwtSecret=***, publicUrl=$publicUrl, passwordLogin=$passwordLogin, oidc=$oidc)"

    companion object {
        const val MIN_SECRET_BYTES = 32

        fun fromEnvironment(env: Map<String, String> = System.getenv()): AuthConfig =
            fromEnvironment(EnvReader(env))

        internal fun fromEnvironment(reader: EnvReader): AuthConfig =
            AuthConfig(
                jwtSecret = reader.required("TRAILOG_JWT_SECRET").toByteArray(Charsets.UTF_8),
                publicUrl = reader.required("TRAILOG_PUBLIC_URL"),
                passwordLogin = reader.optional("TRAILOG_PASSWORD_LOGIN")?.let { parseBoolean(it) } ?: true,
                oidc = OidcConfig.fromEnvironment(reader),
            )

        private fun parseBoolean(value: String): Boolean = when (value.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("TRAILOG_PASSWORD_LOGIN: expected true or false")
        }
    }
}

/**
 * The OpenID Connect identity provider Trailog signs users in through (ADR 0030), as a
 * confidential client. Present only when `TRAILOG_OIDC_ISSUER`, `TRAILOG_OIDC_CLIENT_ID` and
 * `TRAILOG_OIDC_CLIENT_SECRET` are all set; a partial configuration is a startup error, not a
 * silently disabled feature.
 *
 * @property issuer the issuer identifier exactly as the provider publishes it in its discovery
 *   document, trailing slash included (Authentik: `https://<host>/application/o/<slug>/`). HTTPS,
 *   except plain HTTP to a loopback address, which only tests use.
 * @property requiredGroup if set, the user's `groups` claim must contain it, or sign-in is refused.
 * @property displayName what clients label the sign-in button with.
 * @property scopes requested scopes; always includes `openid`.
 */
class OidcConfig(
    val issuer: String,
    val clientId: String,
    val clientSecret: String,
    val requiredGroup: String? = null,
    val displayName: String = DEFAULT_DISPLAY_NAME,
    val scopes: List<String> = DEFAULT_SCOPES,
) {
    init {
        require(isIssuer(issuer)) {
            "TRAILOG_OIDC_ISSUER: not an https URL (plain http is allowed for loopback only): $issuer"
        }
        require(clientId.length <= MAX_VALUE_LENGTH) { "TRAILOG_OIDC_CLIENT_ID is too long" }
        require(clientSecret.length <= MAX_VALUE_LENGTH) { "TRAILOG_OIDC_CLIENT_SECRET is too long" }
        require(displayName.isNotBlank() && displayName.length <= MAX_DISPLAY_NAME) {
            "TRAILOG_OIDC_DISPLAY_NAME must be 1 to $MAX_DISPLAY_NAME characters"
        }
        require(requiredGroup == null || requiredGroup.length <= MAX_VALUE_LENGTH) {
            "TRAILOG_OIDC_REQUIRED_GROUP is too long"
        }
        require("openid" in scopes) { "TRAILOG_OIDC_SCOPES must include openid" }
        require(scopes.all { SCOPE.matches(it) }) { "TRAILOG_OIDC_SCOPES: not a list of scope names" }
    }

    override fun toString(): String =
        "OidcConfig(issuer=$issuer, clientId=$clientId, clientSecret=***, requiredGroup=$requiredGroup, " +
            "displayName=$displayName, scopes=$scopes)"

    companion object {
        const val DEFAULT_DISPLAY_NAME = "Single sign-on"
        val DEFAULT_SCOPES = listOf("openid", "profile", "email")
        private const val MAX_DISPLAY_NAME = 64
        private const val MAX_VALUE_LENGTH = 512
        private val SCOPE = Regex("^[\\x21\\x23-\\x5B\\x5D-\\x7E]{1,64}$")
        private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")

        private const val ISSUER = "TRAILOG_OIDC_ISSUER"
        private const val CLIENT_ID = "TRAILOG_OIDC_CLIENT_ID"
        private const val CLIENT_SECRET = "TRAILOG_OIDC_CLIENT_SECRET"
        private val OPTIONAL = listOf("TRAILOG_OIDC_REQUIRED_GROUP", "TRAILOG_OIDC_DISPLAY_NAME", "TRAILOG_OIDC_SCOPES")

        internal fun fromEnvironment(reader: EnvReader): OidcConfig? {
            val core = listOf(ISSUER, CLIENT_ID, CLIENT_SECRET).associateWith { reader.optional(it) }
            if (core.values.all { it == null }) {
                val stray = OPTIONAL.filter { reader.optional(it) != null }
                require(stray.isEmpty()) {
                    "${stray.firstOrNull()} is set, but $ISSUER, $CLIENT_ID and $CLIENT_SECRET are not"
                }
                return null
            }
            val missing = core.filterValues { it == null }.keys
            require(missing.isEmpty()) {
                "OIDC sign-in is partly configured: ${missing.joinToString()} (or *_FILE) is missing"
            }
            return OidcConfig(
                issuer = core.getValue(ISSUER)!!.trim(),
                clientId = core.getValue(CLIENT_ID)!!.trim(),
                clientSecret = core.getValue(CLIENT_SECRET)!!,
                requiredGroup = reader.optional("TRAILOG_OIDC_REQUIRED_GROUP")?.trim(),
                displayName = reader.optional("TRAILOG_OIDC_DISPLAY_NAME")?.trim() ?: DEFAULT_DISPLAY_NAME,
                scopes = reader.optional("TRAILOG_OIDC_SCOPES")
                    ?.split(' ', ',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.distinct()
                    ?: DEFAULT_SCOPES,
            )
        }

        internal fun isIssuer(value: String): Boolean {
            val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
            val host = uri.host ?: return false
            if (uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null) return false
            return when (uri.scheme?.lowercase()) {
                "https" -> true
                "http" -> host.lowercase() in LOOPBACK
                else -> false
            }
        }
    }
}

/** Connection settings. [toString] never prints the password. */
data class DatabaseConfig(
    val url: String,
    val user: String,
    val password: String,
    val maxPoolSize: Int,
) {
    override fun toString(): String =
        "DatabaseConfig(url=$url, user=$user, password=***, maxPoolSize=$maxPoolSize)"

    companion object {
        /** The database settings alone, for the admin CLI, which needs nothing else to run. */
        fun fromEnvironment(env: Map<String, String> = System.getenv()): DatabaseConfig {
            val reader = EnvReader(env)
            return DatabaseConfig(
                url = reader.required("TRAILOG_DB_URL"),
                user = reader.required("TRAILOG_DB_USER"),
                password = reader.required("TRAILOG_DB_PASSWORD"),
                maxPoolSize = reader.optional("TRAILOG_DB_POOL_SIZE")?.toIntOrNull() ?: 10,
            )
        }
    }
}

internal class EnvReader(private val env: Map<String, String>) {
    fun optional(name: String): String? {
        env[name]?.takeIf { it.isNotBlank() }?.let { return it }
        val file = env["${name}_FILE"]?.takeIf { it.isNotBlank() } ?: return null
        return File(file).readText().trim()
    }

    fun required(name: String): String =
        optional(name) ?: throw IllegalArgumentException("$name (or ${name}_FILE) is required")
}
