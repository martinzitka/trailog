package io.github.martinzitka.trailog.server.auth.oidc

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.util.DefaultResourceRetriever
import com.nimbusds.oauth2.sdk.AuthorizationCode
import com.nimbusds.oauth2.sdk.AuthorizationCodeGrant
import com.nimbusds.oauth2.sdk.ResponseType
import com.nimbusds.oauth2.sdk.Scope
import com.nimbusds.oauth2.sdk.TokenRequest
import com.nimbusds.oauth2.sdk.auth.ClientAuthentication
import com.nimbusds.oauth2.sdk.auth.ClientAuthenticationMethod
import com.nimbusds.oauth2.sdk.auth.ClientSecretBasic
import com.nimbusds.oauth2.sdk.auth.ClientSecretPost
import com.nimbusds.oauth2.sdk.auth.Secret
import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.id.Issuer
import com.nimbusds.oauth2.sdk.id.State
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.oauth2.sdk.token.AccessToken
import com.nimbusds.openid.connect.sdk.AuthenticationRequest
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.OIDCTokenResponse
import com.nimbusds.openid.connect.sdk.OIDCTokenResponseParser
import com.nimbusds.openid.connect.sdk.UserInfoRequest
import com.nimbusds.openid.connect.sdk.UserInfoResponse
import com.nimbusds.openid.connect.sdk.claims.ClaimsSet
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator
import io.github.martinzitka.trailog.server.config.OidcConfig
import org.slf4j.LoggerFactory
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** The identity provider could not be reached, or its discovery document is unusable. */
class IdpUnavailableException : RuntimeException("identity provider unavailable")

/** The provider refused, or answered with something that failed validation. Carries no detail. */
class IdpFailureException : RuntimeException("identity provider sign-in failed")

/** What Trailog takes from a validated sign-in. [toString] names the subject only. */
class OidcIdentity(
    val issuer: String,
    val subject: String,
    val preferredUsername: String?,
    val name: String?,
    /** The `groups` claim, from the ID token or else the userinfo endpoint; null if neither has one. */
    val groups: List<String>?,
) {
    override fun toString(): String = "OidcIdentity(subject=$subject)"
}

/**
 * The relying-party side of OpenID Connect against the one configured issuer (ADR 0030).
 *
 * This is the only code in Trailog that makes an outbound request, and every request goes to the
 * issuer the operator configured or to an endpoint its discovery document names. Nothing is
 * fetched until the first sign-in starts: a server whose provider is down still starts, and
 * [discovered] throws [IdpUnavailableException] until the provider is back.
 *
 * Discovery is cached for [METADATA_TTL]; a failed refresh keeps the previous copy. Signing keys
 * come from the provider's JWKS through Nimbus's caching key source, which refetches on an unknown
 * key id, so key rotation needs nothing from the operator.
 *
 * Nothing here logs a code, token, nonce, claim or exception message: only exception class names.
 */
class OidcProvider(private val config: OidcConfig, private val clock: Clock) {

    private class Discovered(
        val metadata: OIDCProviderMetadata,
        val validator: IDTokenValidator,
        val clientAuth: ClientAuthentication,
        val fetchedAt: Instant,
    )

    @Volatile
    private var cached: Discovered? = null
    private val lock = Any()

    /**
     * Makes sure the discovery document is loaded. Called by the start of a sign-in so a provider
     * outage is a 503 before the user is sent anywhere.
     */
    fun ensureAvailable() {
        discovered()
    }

    /** Where to send the user agent to sign in at the provider. */
    fun authorizationUri(state: String, nonce: String, verifier: String, redirectUri: URI): URI {
        val d = discovered()
        return AuthenticationRequest.Builder(
            ResponseType.CODE,
            Scope(*config.scopes.toTypedArray()),
            ClientID(config.clientId),
            redirectUri,
        )
            .endpointURI(d.metadata.authorizationEndpointURI)
            .state(State(state))
            .nonce(Nonce(nonce))
            .codeChallenge(CodeVerifier(verifier), CodeChallengeMethod.S256)
            .build()
            .toURI()
    }

    /**
     * Redeems an authorization code at the token endpoint and validates the ID token: signature
     * against the provider's keys with an asymmetric algorithm from discovery, `iss`, `aud`,
     * `exp`, `iat` and [nonce]. Falls back to the userinfo endpoint for `groups` when the ID token
     * has none and [needGroups] is set.
     *
     * @throws IdpUnavailableException if discovery cannot be loaded
     * @throws IdpFailureException for any refusal or validation failure
     */
    fun redeem(code: String, verifier: String, nonce: String, redirectUri: URI, needGroups: Boolean): OidcIdentity {
        val d = discovered()
        try {
            val request = TokenRequest.Builder(
                d.metadata.tokenEndpointURI,
                d.clientAuth,
                AuthorizationCodeGrant(AuthorizationCode(code), redirectUri, CodeVerifier(verifier)),
            ).build().toHTTPRequest().withTimeouts()
            val response = OIDCTokenResponseParser.parse(request.send())
            if (!response.indicatesSuccess()) {
                log.warn("Identity provider refused the token request: {}", safeCode(response.toErrorResponse().errorObject?.code))
                throw IdpFailureException()
            }
            val tokens = (response.toSuccessResponse() as? OIDCTokenResponse)?.oidcTokens ?: throw IdpFailureException()
            val idToken = tokens.idToken ?: throw IdpFailureException()
            val claims = d.validator.validate(idToken, Nonce(nonce))
            val subject = claims.subject.value

            var groups = claims.stringList("groups")
            if (groups == null && needGroups) {
                groups = d.metadata.userInfoEndpointURI?.let { userInfoGroups(it, tokens.accessToken, subject) }
            }
            return OidcIdentity(
                issuer = config.issuer,
                subject = subject,
                preferredUsername = claims.getStringClaim("preferred_username"),
                name = claims.getStringClaim("name"),
                groups = groups,
            )
        } catch (e: IdpFailureException) {
            throw e
        } catch (e: Exception) {
            // The class says what kind of failure it was; the message may quote claim values.
            log.warn("Identity provider sign-in failed: {}", e.javaClass.name)
            throw IdpFailureException()
        }
    }

    private fun userInfoGroups(endpoint: URI, accessToken: AccessToken, subject: String): List<String>? {
        val request = UserInfoRequest(endpoint, accessToken).toHTTPRequest().withTimeouts()
        val response = UserInfoResponse.parse(request.send())
        if (!response.indicatesSuccess()) {
            log.warn("Identity provider refused the userinfo request: {}", safeCode(response.toErrorResponse().errorObject?.code))
            throw IdpFailureException()
        }
        val info = response.toSuccessResponse().userInfo ?: throw IdpFailureException()
        // OIDC Core 5.3.2: a userinfo response for another subject must not be used.
        if (info.subject.value != subject) throw IdpFailureException()
        return info.stringList("groups")
    }

    private fun discovered(): Discovered {
        cached?.takeIf { fresh(it) }?.let { return it }
        synchronized(lock) {
            val current = cached
            if (current != null && fresh(current)) return current
            return try {
                load().also { cached = it }
            } catch (e: IdpUnavailableException) {
                if (current != null) {
                    log.warn("Identity provider discovery refresh failed; keeping the previous copy")
                    current
                } else {
                    throw e
                }
            }
        }
    }

    private fun fresh(d: Discovered) = Duration.between(d.fetchedAt, clock.instant()) < METADATA_TTL

    private fun load(): Discovered {
        val metadata = try {
            // Checks that the document's issuer is exactly the configured one.
            OIDCProviderMetadata.resolve(Issuer(config.issuer), CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
        } catch (e: Exception) {
            log.warn(
                "Identity provider discovery failed ({}); check that it is up and that TRAILOG_OIDC_ISSUER " +
                    "is exactly the issuer it publishes",
                e.javaClass.name,
            )
            throw IdpUnavailableException()
        }
        val algorithms = metadata.idTokenJWSAlgs.orEmpty().filter { it in ASYMMETRIC }.toSet()
        if (algorithms.isEmpty()) {
            log.warn(
                "The identity provider offers no asymmetric ID token signing algorithm; " +
                    "configure a signing key for the client (Authentik: the provider's Signing Key)",
            )
            throw IdpUnavailableException()
        }
        val jwksUri = metadata.jwkSetURI ?: run {
            log.warn("The identity provider's discovery document has no jwks_uri")
            throw IdpUnavailableException()
        }
        if (metadata.authorizationEndpointURI == null || metadata.tokenEndpointURI == null) {
            log.warn("The identity provider's discovery document lacks an authorization or token endpoint")
            throw IdpUnavailableException()
        }
        val clientAuth = clientAuthentication(metadata) ?: run {
            log.warn("The identity provider supports neither client_secret_basic nor client_secret_post")
            throw IdpUnavailableException()
        }
        val keys = JWKSourceBuilder
            .create<SecurityContext>(jwksUri.toURL(), DefaultResourceRetriever(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, JWKS_SIZE_LIMIT))
            .build()
        val validator = IDTokenValidator(
            Issuer(config.issuer),
            ClientID(config.clientId),
            JWSVerificationKeySelector(algorithms, keys),
            null,
        ).apply { maxClockSkew = MAX_CLOCK_SKEW_SECONDS }
        log.info("Identity provider discovery loaded")
        return Discovered(metadata, validator, clientAuth, clock.instant())
    }

    private fun clientAuthentication(metadata: OIDCProviderMetadata): ClientAuthentication? {
        val supported = metadata.tokenEndpointAuthMethods
        val id = ClientID(config.clientId)
        val secret = Secret(config.clientSecret)
        return when {
            // Absent means the default, client_secret_basic (OIDC Discovery 1.0, section 3).
            supported == null || ClientAuthenticationMethod.CLIENT_SECRET_BASIC in supported -> ClientSecretBasic(id, secret)
            ClientAuthenticationMethod.CLIENT_SECRET_POST in supported -> ClientSecretPost(id, secret)
            else -> null
        }
    }

    private fun HTTPRequest.withTimeouts(): HTTPRequest = apply {
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        followRedirects = false
    }

    private fun ClaimsSet.stringList(name: String): List<String>? =
        runCatching { getStringListClaim(name) }.getOrNull()

    companion object {
        private val log = LoggerFactory.getLogger(OidcProvider::class.java)

        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 10_000
        private const val JWKS_SIZE_LIMIT = 256 * 1024
        private const val MAX_CLOCK_SKEW_SECONDS = 60
        val METADATA_TTL: Duration = Duration.ofHours(1)

        /**
         * ID token algorithms accepted, whatever discovery says. No `none`, and no HS*: an
         * HMAC-signed ID token is keyed with the client secret, so anyone holding the secret
         * could mint one, and Authentik falls back to it only when no signing key is set.
         */
        private val ASYMMETRIC = setOf(
            JWSAlgorithm.RS256, JWSAlgorithm.RS384, JWSAlgorithm.RS512,
            JWSAlgorithm.PS256, JWSAlgorithm.PS384, JWSAlgorithm.PS512,
            JWSAlgorithm.ES256, JWSAlgorithm.ES384, JWSAlgorithm.ES512,
            JWSAlgorithm.EdDSA, JWSAlgorithm.Ed25519,
        )

        /** An OAuth error code is safe to log only if it looks like one. */
        private fun safeCode(code: String?): String =
            code?.takeIf { Regex("^[a-z_]{1,40}$").matches(it) } ?: "unrecognised"
    }
}
