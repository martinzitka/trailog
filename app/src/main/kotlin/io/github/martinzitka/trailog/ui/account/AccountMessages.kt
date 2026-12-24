package io.github.martinzitka.trailog.ui.account

import androidx.annotation.StringRes
import io.github.martinzitka.trailog.R
import io.github.martinzitka.trailog.remote.ApiError
import io.github.martinzitka.trailog.remote.ServerSession
import io.github.martinzitka.trailog.remote.ServerUrl

/** A string resource and its one optional format argument. */
data class Message(@StringRes val res: Int, val arg: Int? = null)

/**
 * The sentence for each failure. Pure, so the mapping is unit-tested without Compose. No server
 * free text and no exception message ever reaches the screen — only these.
 */
fun ApiError.message(): Message = when (this) {
    ApiError.Network -> Message(R.string.account_error_network)
    ApiError.Certificate -> Message(R.string.account_error_certificate)
    ApiError.NotTrailog -> Message(R.string.account_error_not_trailog)
    ApiError.SignedOut -> Message(R.string.account_error_signed_out)
    ApiError.Storage -> Message(R.string.account_error_storage)
    is ApiError.Http -> when {
        code == "invalid_credentials" -> Message(R.string.account_error_credentials)
        code == "invalid_grant" -> Message(R.string.account_error_grant)
        // Password sign-in switched off: the server does not route /login at all (ADR 0029).
        status == 404 -> Message(R.string.account_error_password_disabled)
        status == 429 -> Message(R.string.account_error_rate_limited)
        status >= 500 -> Message(R.string.account_error_server, status)
        else -> Message(R.string.account_error_refused, status)
    }
    is ApiError.BrowserSignIn -> when (code) {
        "access_denied" -> Message(R.string.account_error_browser_denied)
        "not_in_group" -> Message(R.string.account_error_browser_not_in_group)
        "account_disabled" -> Message(R.string.account_error_browser_disabled)
        ServerSession.EXPIRED -> Message(R.string.account_error_browser_expired)
        AccountViewModel.NO_BROWSER -> Message(R.string.account_error_no_browser)
        else -> Message(R.string.account_error_browser)
    }
}

fun ServerProblem.message(): Message = when (this) {
    is ServerProblem.Invalid -> when (problem) {
        ServerUrl.Problem.EMPTY -> Message(R.string.account_server_empty)
        ServerUrl.Problem.NOT_HTTPS -> Message(R.string.account_server_not_https)
        ServerUrl.Problem.MALFORMED -> Message(R.string.account_server_malformed)
    }
    is ServerProblem.Unreachable -> error.message()
    ServerProblem.NoSignInMethods -> Message(R.string.account_server_no_methods)
}
