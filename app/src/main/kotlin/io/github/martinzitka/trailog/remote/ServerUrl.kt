package io.github.martinzitka.trailog.remote

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * The base URL of the user's own Trailog server: `https://host[:port][/path]`, normalised, with no
 * trailing slash, user info, query or fragment.
 *
 * This is the only host the app's API client will ever talk to (ADR 0033). Holding it as its own
 * type rather than a string means a request can be checked against it before a token is attached.
 *
 * Only https is accepted. CLAUDE.md requires TLS for the API, and the tokens sent to this URL are
 * bearer credentials: on plain http anyone on the path could replay them.
 */
class ServerUrl private constructor(
    /** The normalised URL, e.g. `https://trailog.example.org` or `https://example.org/trailog`. */
    val value: String,
    internal val host: String,
    internal val port: Int,
) {
    /** `https://host[:port]` — what a request's own URL must match before it carries a token. */
    internal fun sameOrigin(scheme: String, host: String, port: Int): Boolean =
        scheme.equals(HTTPS, ignoreCase = true) &&
            host.equals(this.host, ignoreCase = true) &&
            port == this.port

    override fun equals(other: Any?): Boolean = other is ServerUrl && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    /** Why an entered address was not accepted. */
    enum class Problem {
        /** Nothing entered. */
        EMPTY,

        /** `http://` — refused because the API is TLS only. */
        NOT_HTTPS,

        /** Not a URL, another scheme, no host, or carrying user info, a query or a fragment. */
        MALFORMED,
    }

    sealed interface Parsed {
        data class Valid(val url: ServerUrl) : Parsed
        data class Invalid(val problem: Problem) : Parsed
    }

    companion object {
        private const val HTTPS = "https"
        private const val DEFAULT_PORT = 443

        /**
         * Parses what the user typed. A bare host name (`trailog.example.org`) is taken as https,
         * because nobody types the scheme on a phone; an explicit `http://` is refused rather than
         * silently upgraded, so the user learns why and can fix the server instead.
         */
        fun parse(input: String): Parsed {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return Parsed.Invalid(Problem.EMPTY)
            val withScheme = if ("://" in trimmed) trimmed else "$HTTPS://$trimmed"
            val uri = try {
                URI(withScheme)
            } catch (_: URISyntaxException) {
                return Parsed.Invalid(Problem.MALFORMED)
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme == "http") return Parsed.Invalid(Problem.NOT_HTTPS)
            if (scheme != HTTPS) return Parsed.Invalid(Problem.MALFORMED)
            val host = uri.host?.lowercase(Locale.ROOT)
            if (host.isNullOrEmpty() || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
                return Parsed.Invalid(Problem.MALFORMED)
            }
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val port = if (uri.port == -1) DEFAULT_PORT else uri.port
            val authority = if (uri.port == -1 || uri.port == DEFAULT_PORT) host else "$host:${uri.port}"
            return Parsed.Valid(ServerUrl("$HTTPS://$authority$path", host, port))
        }

        /** For values this app stored itself; null if one somehow no longer parses. */
        fun fromStored(value: String?): ServerUrl? =
            value?.let { (parse(it) as? Parsed.Valid)?.url }
    }
}
