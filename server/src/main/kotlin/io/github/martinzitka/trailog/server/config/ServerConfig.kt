package io.github.martinzitka.trailog.server.config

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
 */
data class ServerConfig(
    val host: String,
    val port: Int,
    val database: DatabaseConfig,
    val corsOrigins: List<String>,
    val auth: AuthConfig,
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
 */
class AuthConfig(
    val jwtSecret: ByteArray,
    val publicUrl: String,
    val passwordLogin: Boolean,
) {
    init {
        require(jwtSecret.size >= MIN_SECRET_BYTES) {
            "TRAILOG_JWT_SECRET must be at least $MIN_SECRET_BYTES bytes"
        }
        require(ServerConfig.isOrigin(publicUrl)) { "TRAILOG_PUBLIC_URL: not an origin: $publicUrl" }
    }

    override fun toString(): String =
        "AuthConfig(jwtSecret=***, publicUrl=$publicUrl, passwordLogin=$passwordLogin)"

    companion object {
        const val MIN_SECRET_BYTES = 32

        fun fromEnvironment(env: Map<String, String> = System.getenv()): AuthConfig =
            fromEnvironment(EnvReader(env))

        internal fun fromEnvironment(reader: EnvReader): AuthConfig =
            AuthConfig(
                jwtSecret = reader.required("TRAILOG_JWT_SECRET").toByteArray(Charsets.UTF_8),
                publicUrl = reader.required("TRAILOG_PUBLIC_URL"),
                passwordLogin = reader.optional("TRAILOG_PASSWORD_LOGIN")?.let { parseBoolean(it) } ?: true,
            )

        private fun parseBoolean(value: String): Boolean = when (value.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("TRAILOG_PASSWORD_LOGIN: expected true or false")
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
