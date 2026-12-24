package io.github.martinzitka.trailog.server.auth.oidc

import io.github.martinzitka.trailog.server.support.FakeIdp
import io.github.martinzitka.trailog.server.support.Pkce
import io.github.martinzitka.trailog.server.support.browser
import io.github.martinzitka.trailog.server.support.captureLogs
import io.github.martinzitka.trailog.server.support.jsonBody
import io.github.martinzitka.trailog.server.support.oidcExchange
import io.github.martinzitka.trailog.server.support.oidcLand
import io.github.martinzitka.trailog.server.support.oidcStart
import io.github.martinzitka.trailog.server.support.oidcTestConfig
import io.github.martinzitka.trailog.server.support.location
import io.github.martinzitka.trailog.server.support.refreshCookieValue
import io.github.martinzitka.trailog.server.support.str
import io.github.martinzitka.trailog.server.support.withServer
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ADR 0030: no authorization code, state, nonce, PKCE verifier, ID token, provider access token,
 * login code, Trailog token or client secret is ever logged, and no ID token claim but the user id.
 * Every OIDC flow, successful and failing, runs with the logs captured at DEBUG.
 */
class OidcLogScrubbingTest {
    @Test
    fun `OIDC flows log no secrets`() {
        val secrets = mutableListOf<Pair<String, String>>()
        FakeIdp().use { idp ->
            secrets += "client secret" to idp.clientSecret
            val person = FakeIdp.Person(name = "Secret Name", groups = listOf("secret-group"))
            secrets += "preferred_username" to person.preferredUsername!!
            secrets += "name claim" to person.name!!
            secrets += "subject" to person.subject
            secrets += "group" to "secret-group"

            val logs = captureLogs {
                withServer(oidcTestConfig(idp)) {
                    val browser = browser()

                    // Mobile and web, all the way to tokens.
                    for (clientType in listOf("mobile", "web")) {
                        val landing = browser.oidcLand(idp, person, clientType = clientType)
                        secrets += "$clientType login code" to landing.code!!
                        secrets += "$clientType client verifier" to landing.pkce.verifier
                        secrets += "$clientType client state" to landing.clientState!!
                        val response = browser.oidcExchange(landing.code!!, landing.pkce.verifier, clientType)
                        assertEquals(HttpStatusCode.OK, response.status)
                        secrets += "$clientType access token" to response.jsonBody().str("accessToken")
                        if (clientType == "mobile") {
                            secrets += "refresh token" to response.jsonBody().str("refreshToken")
                        } else {
                            secrets += "refresh cookie" to response.refreshCookieValue()!!
                        }
                    }

                    // Failures: an ID token with the wrong nonce, a provider error, a wrong verifier,
                    // a replayed state.
                    browser.oidcLand(idp, person, FakeIdp.Tweak(nonce = "wrong-" + Pkce().verifier))
                    val state = idp.stateOf(browser.oidcStart().location())
                    secrets += "errored state" to state
                    browser.get("/api/v1/auth/oidc/callback?state=$state&error=server_error&error_description=leak-me")
                    secrets += "provider error description" to "leak-me"
                    val wrong = browser.oidcLand(idp, person)
                    secrets += "burned login code" to wrong.code!!
                    val badVerifier = Pkce().verifier
                    secrets += "wrong verifier" to badVerifier
                    browser.oidcExchange(wrong.code!!, badVerifier)
                    browser.get("/api/v1/auth/oidc/callback?state=$state&code=replayed-code-${Pkce().verifier}")
                }
            }.joinToString("\n")
            secrets += idp.seen

            // The capture saw the flows, so the search below is not vacuous.
            assertTrue("GET /api/v1/auth/oidc/callback -> 302" in logs, logs)
            assertTrue("POST /api/v1/auth/oidc/exchange -> 200" in logs, logs)
            assertTrue("idp_error" in logs, logs)

            val leaked = secrets.filter { (_, value) -> value in logs }.map { it.first }
            if (leaked.isNotEmpty()) fail("Logged: $leaked")
        }
    }
}
