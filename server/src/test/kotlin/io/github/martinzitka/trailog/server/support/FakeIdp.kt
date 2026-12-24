package io.github.martinzitka.trailog.server.support

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.martinzitka.trailog.server.auth.Secrets
import io.github.martinzitka.trailog.server.auth.oidc.OidcLogin
import io.github.martinzitka.trailog.server.config.OidcConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

/**
 * A minimal OpenID Connect provider for the tests, on a loopback port: discovery, JWKS, token and
 * userinfo endpoints, RS256 ID tokens. The authorization endpoint is never fetched; a test reads
 * the server's redirect to it and calls [authorize], which plays the user signing in.
 *
 * Written here rather than using a mock-server dependency so each test can break exactly one
 * thing about the ID token (nonce, audience, issuer, expiry, signature, algorithm) and observe
 * every secret that passes through, for the log-scrubbing test. Signing uses Nimbus, which the
 * server already depends on.
 */
class FakeIdp(
    /** `id_token_signing_alg_values_supported`. */
    private val signingAlgs: List<String> = listOf("RS256"),
) : AutoCloseable {

    /** One person at the provider. [groups] null leaves the claim out of the ID token. */
    class Person(
        val subject: String = "sub-" + UUID.randomUUID(),
        val preferredUsername: String? = "rider-" + UUID.randomUUID().toString().take(8),
        val name: String? = "Test Rider",
        val groups: List<String>? = null,
        /** `groups` from the userinfo endpoint; null leaves it out there too. */
        val userinfoGroups: List<String>? = null,
    )

    /** One deliberate defect in the ID token. */
    class Tweak(
        val nonce: String? = null,
        val audience: String? = null,
        val issuer: String? = null,
        val expired: Boolean = false,
        val badSignature: Boolean = false,
        val algNone: Boolean = false,
        val hs256: Boolean = false,
    )

    private class Grant(
        val person: Person,
        val nonce: String,
        val challenge: String,
        val redirectUri: String,
        val tweak: Tweak,
    )

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val port: Int get() = server.address.port
    val issuer: String get() = "http://127.0.0.1:$port/application/o/trailog/"
    val clientId = "trailog-" + UUID.randomUUID().toString().take(8)
    val clientSecret = "cs-" + Secrets.token(24)

    private val key: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate()
    private val otherKey: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate()

    private val grants = ConcurrentHashMap<String, Grant>()
    private val accessTokens = ConcurrentHashMap<String, Person>()

    /** Every secret value that crossed this provider, by label, for the log-scrubbing test. */
    val seen: MutableList<Pair<String, String>> = CopyOnWriteArrayList()

    @Volatile
    var tokenRequests = 0
        private set

    @Volatile
    var userinfoRequests = 0
        private set

    init {
        server.createContext("/application/o/trailog/.well-known/openid-configuration") { ex -> discovery(ex) }
        server.createContext("/jwks") { ex -> respond(ex, 200, JWKSet(key.toPublicJWK()).toString()) }
        server.createContext("/token") { ex -> token(ex) }
        server.createContext("/userinfo") { ex -> userinfo(ex) }
        server.start()
    }

    fun config(requiredGroup: String? = null, displayName: String = "Authentik"): OidcConfig =
        OidcConfig(issuer, clientId, clientSecret, requiredGroup, displayName)

    /**
     * The user signs in at the provider: checks the server's authorization request in [location]
     * and returns the callback path the provider would redirect the browser to.
     */
    fun authorize(location: String, person: Person = Person(), tweak: Tweak = Tweak()): String {
        val q = query(location)
        assertEquals("http://127.0.0.1:$port/authorize", location.substringBefore('?'))
        assertEquals("code", q["response_type"])
        assertEquals(clientId, q["client_id"])
        assertEquals("S256", q["code_challenge_method"])
        assertEquals("openid profile email", q["scope"])
        val redirect = q.getValue("redirect_uri")
        assertEquals(TEST_PUBLIC_URL + OidcLogin.CALLBACK_PATH, redirect)
        val state = q.getValue("state")
        val nonce = q.getValue("nonce")
        val code = "ac-" + Secrets.token(24)
        grants[code] = Grant(person, nonce, q.getValue("code_challenge"), redirect, tweak)
        seen += "state" to state
        seen += "nonce" to nonce
        seen += "authorization code" to code
        return "${OidcLogin.CALLBACK_PATH}?code=$code&state=$state"
    }

    /** The state out of a server redirect to the authorization endpoint. */
    fun stateOf(location: String): String = query(location).getValue("state")

    private fun discovery(ex: HttpExchange) {
        val base = "http://127.0.0.1:$port"
        val body = buildJsonObject {
            put("issuer", issuer)
            put("authorization_endpoint", "$base/authorize")
            put("token_endpoint", "$base/token")
            put("userinfo_endpoint", "$base/userinfo")
            put("jwks_uri", "$base/jwks")
            put("response_types_supported", strings("code"))
            put("subject_types_supported", strings("public"))
            put("id_token_signing_alg_values_supported", JsonArray(signingAlgs.map(::JsonPrimitive)))
            put("token_endpoint_auth_methods_supported", strings("client_secret_basic", "client_secret_post"))
            put("code_challenge_methods_supported", strings("S256"))
        }
        respond(ex, 200, body.toString())
    }

    private fun token(ex: HttpExchange) {
        tokenRequests++
        val form = parseForm(ex.requestBody.readBytes().decodeToString())
        val basic = "Basic " + Base64.getEncoder().encodeToString("$clientId:$clientSecret".toByteArray())
        if (ex.requestHeaders.getFirst("Authorization") != basic) return error(ex, 401, "invalid_client")
        if (form["grant_type"] != "authorization_code") return error(ex, 400, "unsupported_grant_type")
        val grant = form["code"]?.let { grants.remove(it) } ?: return error(ex, 400, "invalid_grant")
        val verifier = form["code_verifier"] ?: return error(ex, 400, "invalid_grant")
        seen += "provider-leg verifier" to verifier
        if (OidcLogin.s256(verifier) != grant.challenge) return error(ex, 400, "invalid_grant")
        if (form["redirect_uri"] != grant.redirectUri) return error(ex, 400, "invalid_grant")

        val idToken = idToken(grant)
        val accessToken = "at-" + Secrets.token(24)
        accessTokens[accessToken] = grant.person
        seen += "ID token" to idToken
        seen += "provider access token" to accessToken
        val body = buildJsonObject {
            put("access_token", accessToken)
            put("token_type", "Bearer")
            put("expires_in", 300)
            put("id_token", idToken)
        }
        respond(ex, 200, body.toString())
    }

    private fun idToken(grant: Grant): String {
        val t = grant.tweak
        val now = Instant.now()
        val iat = if (t.expired) now.minusSeconds(1200) else now
        val claims = JWTClaimsSet.Builder()
            .issuer(t.issuer ?: issuer)
            .subject(grant.person.subject)
            .audience(t.audience ?: clientId)
            .issueTime(Date.from(iat))
            .expirationTime(Date.from(iat.plusSeconds(300)))
            .claim("nonce", t.nonce ?: grant.nonce)
            .apply {
                grant.person.preferredUsername?.let { claim("preferred_username", it) }
                grant.person.name?.let { claim("name", it) }
                grant.person.groups?.let { claim("groups", it) }
            }
            .build()
        if (t.algNone) return PlainJWT(claims).serialize()
        if (t.hs256) {
            val jwt = SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims)
            jwt.sign(com.nimbusds.jose.crypto.MACSigner(clientSecret.toByteArray().copyOf(32)))
            return jwt.serialize()
        }
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").type(JOSEObjectType.JWT).build(), claims)
        jwt.sign(RSASSASigner(if (t.badSignature) otherKey else key))
        return jwt.serialize()
    }

    private fun userinfo(ex: HttpExchange) {
        userinfoRequests++
        val person = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.let { accessTokens[it] }
            ?: return error(ex, 401, "invalid_token")
        val body = buildJsonObject {
            put("sub", person.subject)
            person.userinfoGroups?.let { put("groups", JsonArray(it.map(::JsonPrimitive))) }
        }
        respond(ex, 200, body.toString())
    }

    private fun error(ex: HttpExchange, status: Int, code: String) =
        respond(ex, status, buildJsonObject { put("error", code) }.toString())

    private fun respond(ex: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.responseHeaders.add("Cache-Control", "no-store")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    override fun close() = server.stop(0)

    companion object {
        private fun strings(vararg values: String): JsonElement = JsonArray(values.map(::JsonPrimitive))

        fun query(url: String): Map<String, String> = parseForm(URI(url).rawQuery.orEmpty())

        private fun parseForm(text: String): Map<String, String> =
            text.split('&').filter { it.isNotEmpty() }.associate {
                val (k, v) = (it.split('=', limit = 2) + "").take(2)
                URLDecoder.decode(k, Charsets.UTF_8) to URLDecoder.decode(v, Charsets.UTF_8)
            }
    }
}
