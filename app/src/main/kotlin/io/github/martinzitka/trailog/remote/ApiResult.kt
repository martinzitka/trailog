package io.github.martinzitka.trailog.remote

/**
 * The outcome of a call to the Trailog server. Failures are values, not exceptions, because every
 * one of them is an expected state on a phone — no signal, a server that is down, a session that
 * was revoked from another device — and each has to reach the screen as a sentence, not a crash.
 */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>
    data class Failure(val error: ApiError) : ApiResult<Nothing>
}

/**
 * Why a call failed. Deliberately coarse: the UI turns each into one string resource, and nothing
 * here carries a server's free-text message, an exception message or a URL with a token in it.
 */
sealed interface ApiError {
    /** No connection, DNS failure, timeout, connection reset. Worth retrying later. */
    data object Network : ApiError

    /**
     * TLS failed: usually a certificate the phone does not trust. Only publicly trusted
     * certificates are accepted; a private CA is not supported (ADR 0033).
     */
    data object Certificate : ApiError

    /** Something answered, but not like a Trailog server: wrong URL, a proxy's error page. */
    data object NotTrailog : ApiError

    /**
     * The server answered with an error status. [code] is the server's stable error code
     * (`invalid_credentials`, `invalid_token`, ...) when it sent one.
     */
    data class Http(val status: Int, val code: String?) : ApiError

    /** The identity provider sign-in ended with this error code on the redirect (ADR 0030). */
    data class BrowserSignIn(val code: String) : ApiError

    /**
     * The phone could not store the session securely (the Keystore refused). Nothing was kept;
     * signing in again usually works.
     */
    data object Storage : ApiError

    /** No session: never signed in, signed out, or the session ended and could not be refreshed. */
    data object SignedOut : ApiError
}

/** The value, or null on failure. */
fun <T> ApiResult<T>.valueOrNull(): T? = (this as? ApiResult.Success)?.value

/** Transforms a success, passing a failure through. */
inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Success -> ApiResult.Success(transform(value))
    is ApiResult.Failure -> this
}
