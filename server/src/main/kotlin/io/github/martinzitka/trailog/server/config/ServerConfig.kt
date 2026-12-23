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
 */
data class ServerConfig(
    val host: String,
    val port: Int,
    val database: DatabaseConfig,
    val corsOrigins: List<String>,
) {
    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): ServerConfig {
            val reader = EnvReader(env)
            return ServerConfig(
                host = reader.optional("TRAILOG_HOST") ?: "0.0.0.0",
                port = reader.optional("TRAILOG_PORT")?.let { parsePort(it) } ?: 8080,
                database = DatabaseConfig(
                    url = reader.required("TRAILOG_DB_URL"),
                    user = reader.required("TRAILOG_DB_USER"),
                    password = reader.required("TRAILOG_DB_PASSWORD"),
                    maxPoolSize = reader.optional("TRAILOG_DB_POOL_SIZE")?.toIntOrNull() ?: 10,
                ),
                corsOrigins = reader.optional("TRAILOG_CORS_ORIGINS")
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.onEach { require(isOrigin(it)) { "TRAILOG_CORS_ORIGINS: not an origin: $it" } }
                    .orEmpty(),
            )
        }

        private fun parsePort(value: String): Int =
            value.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw IllegalArgumentException("TRAILOG_PORT: not a port: $value")

        private fun isOrigin(value: String): Boolean =
            Regex("^https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?$").matches(value)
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
