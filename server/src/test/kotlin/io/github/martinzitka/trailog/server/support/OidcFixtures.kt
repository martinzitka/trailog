package io.github.martinzitka.trailog.server.support

import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.auth.oidc.OidcLogin
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The release app's redirect URI. */
const val MOBILE_REDIRECT = "io.github.martinzitka.trailog:/oauth2redirect"

/** A web client origin on the CORS allowlist of [oidcTestConfig]. */
const val OIDC_WEB_ORIGIN = "https://app.trailog.test"
const val WEB_REDIRECT = "$OIDC_WEB_ORIGIN/auth/callback"

/** A client's PKCE pair, made fresh per sign-in. */
class Pkce(val verifier: String = Secrets.token(32)) {
    val challenge: String = OidcLogin.s256(verifier)
}

fun oidcTestConfig(idp: FakeIdp, requiredGroup: String? = null, passwordLogin: Boolean = true) =
    testConfig(
        corsOrigins = listOf(OIDC_WEB_ORIGIN),
        auth = testAuthConfig(passwordLogin = passwordLogin, oidc = idp.config(requiredGroup)),
    )

/** A test client that shows redirects instead of following them: the flow is all redirects. */
fun ApplicationTestBuilder.browser(): HttpClient = createClient { followRedirects = false }

suspend fun HttpClient.oidcStart(
    pkce: Pkce = Pkce(),
    clientType: String = "mobile",
    redirectUri: String? = if (clientType == "web") WEB_REDIRECT else MOBILE_REDIRECT,
    state: String? = "client-" + Secrets.token(8),
    method: String? = "S256",
): HttpResponse = get("/api/v1/auth/oidc/start") {
    url {
        parameters.append("clientType", clientType)
        redirectUri?.let { parameters.append("redirectUri", it) }
        parameters.append("codeChallenge", pkce.challenge)
        method?.let { parameters.append("codeChallengeMethod", it) }
        state?.let { parameters.append("state", it) }
    }
    header(HttpHeaders.UserAgent, TEST_UA)
}

fun HttpResponse.location(): String = assertNotNull(headers[HttpHeaders.Location], "no Location header")

/** The outcome of start, provider sign-in and callback: where the browser lands at the client. */
class Landing(val location: String, val pkce: Pkce, val clientState: String?) {
    val params: Map<String, String> get() = FakeIdp.query(location)
    val code: String? get() = params["code"]
    val error: String? get() = params["error"]
}

/** Start, sign in at [idp] as [person], follow the callback. Asserts only the redirects happen. */
suspend fun HttpClient.oidcLand(
    idp: FakeIdp,
    person: FakeIdp.Person = FakeIdp.Person(),
    tweak: FakeIdp.Tweak = FakeIdp.Tweak(),
    clientType: String = "mobile",
    redirectUri: String = if (clientType == "web") WEB_REDIRECT else MOBILE_REDIRECT,
    pkce: Pkce = Pkce(),
): Landing {
    val clientState = "client-" + Secrets.token(8)
    val start = oidcStart(pkce, clientType, redirectUri, clientState)
    assertEquals(HttpStatusCode.Found, start.status)
    val callback = get(idp.authorize(start.location(), person, tweak))
    assertEquals(HttpStatusCode.Found, callback.status)
    val location = callback.location()
    assertTrue(location.startsWith(redirectUri) && location.length > redirectUri.length, location)
    return Landing(location, pkce, clientState)
}

suspend fun HttpClient.oidcExchange(code: String, verifier: String, clientType: String = "mobile"): HttpResponse =
    postJson("/api/v1/auth/oidc/exchange", json("code" to code, "codeVerifier" to verifier, "clientType" to clientType))

/** A complete mobile sign-in through [idp]. */
suspend fun HttpClient.oidcSignInMobile(idp: FakeIdp, person: FakeIdp.Person = FakeIdp.Person()): MobileTokens {
    val landing = oidcLand(idp, person)
    val code = assertNotNull(landing.code, landing.location)
    val response = oidcExchange(code, landing.pkce.verifier)
    assertEquals(HttpStatusCode.OK, response.status)
    val body = response.jsonBody()
    return MobileTokens(body.str("accessToken"), body.str("refreshToken"))
}
