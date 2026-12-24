package io.github.martinzitka.trailog.ui.account

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import io.github.martinzitka.trailog.remote.ServerSession
import io.github.martinzitka.trailog.ui.MainActivity

/**
 * Receives the redirect back from a browser sign-in, `<applicationId>:/oauth2redirect?code=…`
 * (ADR 0030, ADR 0033), hands it to [ServerSession], and brings the app back to the front.
 *
 * A separate, invisible activity rather than an intent filter on [MainActivity], so the main
 * activity's launch mode does not have to change: starting [MainActivity] with `CLEAR_TOP` and
 * `SINGLE_TOP` closes the Custom Tab above it and returns the user to the screen they started the
 * sign-in from, or starts it afresh if the process was killed meanwhile.
 *
 * Exported because the browser has to reach it, which means any app can. That is safe: the session
 * drops a redirect that does not carry the state of the sign-in this app started, and a login code
 * is useless without the PKCE verifier, which never leaves the app.
 */
class BrowserSignInRedirectActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.dataString?.let { ServerSession.get(this).onBrowserRedirect(it) }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
