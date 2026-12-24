package io.github.martinzitka.trailog.remote

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import javax.net.ssl.SSLException

/** Where the app stands with its server. Observed through [ServerSession.state]. */
sealed interface AccountState {

    /** Reading the stored account at startup, off the main thread. Brief. */
    data object Loading : AccountState

    /**
     * No session. The app is fully functional like this, forever (CLAUDE.md, local-first).
     *
     * @param lastServer the server last used, to prefill the sign-in screen; null if none.
     * @param notice why the user is here, when that is worth saying.
     */
    data class SignedOut(val lastServer: ServerUrl?, val notice: SignedOutNotice? = null) : AccountState

    /**
     * A browser sign-in has been started and the app is waiting for the redirect back.
     *
     * @param completing the redirect has arrived and the login code is being exchanged.
     */
    data class AwaitingBrowser(val server: ServerUrl, val completing: Boolean = false) : AccountState

    data class SignedIn(val server: ServerUrl, val account: Account) : AccountState
}

/** Why the app is signed out, when the user did not just ask for it. */
sealed interface SignedOutNotice {
    /**
     * The session ended on the server — revoked from another device, refresh-token reuse
     * detected, or unused for too long — and the app's tokens were cleared.
     */
    data object SessionEnded : SignedOutNotice

    /** A browser sign-in did not complete. */
    data class BrowserSignInFailed(val error: ApiError) : SignedOutNotice
}

/**
 * The app's connection to the user's own Trailog server: sign-in, sign-out, and the authenticated
 * call every later feature (sync, M3.3) goes through. ADR 0033.
 *
 * **Only the configured server.** Every request goes to the [ServerUrl] the user entered. An
 * [authorized] request whose URL points anywhere else is refused before it is sent, so a token
 * can never be attached to a request for another host. The browser sign-in opens that same
 * server's `/oidc/start`; where it goes from there is the server operator's identity provider.
 *
 * **Tokens.** The access token is attached to [authorized] calls. A 401 triggers one refresh with
 * the rotating refresh token and one retry. Refreshes are single-flight: concurrent 401s wait for
 * one refresh rather than each spending the refresh token, which the server would treat as reuse
 * and answer by revoking the session. The new pair is persisted atomically before it is used. A
 * refresh the server refuses (expired, revoked, reuse detected) clears the tokens and moves to
 * [AccountState.SignedOut] with [SignedOutNotice.SessionEnded]. A refresh that merely fails to
 * reach the server keeps the tokens: being offline is not being signed out.
 *
 * **Nothing is logged.** No token, code, verifier, password or response body is written anywhere
 * but [TokenStore].
 *
 * @param redirectUri `<applicationId>:/oauth2redirect`, which differs between the release and
 *   debug builds; the server allows exactly those two (ADR 0030).
 */
class ServerSession(
    private val tokens: TokenStore,
    private val prefs: AccountPrefs,
    engine: HttpClientEngine,
    private val redirectUri: String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + io),
    private val clock: () -> Long = System::currentTimeMillis,
    random: SecureRandom = SecureRandom(),
) {
    private val http: HttpClient = trailogHttpClient(engine)
    private val pkce = Pkce(random)

    /**
     * Serialises every change to the stored tokens: refresh, sign-in and sign-out. This is what
     * makes refresh single-flight, and what stops a refresh finishing after a sign-out from
     * writing the old session's tokens back.
     */
    private val tokenLock = Mutex()

    private val _state = MutableStateFlow<AccountState>(AccountState.Loading)

    /** The account state. Starts at [AccountState.Loading] until storage has been read. */
    val state: StateFlow<AccountState> = _state.asStateFlow()

    init {
        scope.launch {
            val loaded = loadState()
            _state.compareAndSet(AccountState.Loading, loaded)
        }
    }

    // ---- sign-in -------------------------------------------------------------------------------

    /** `GET /api/v1/auth/methods`: which sign-in methods [server] offers. Unauthenticated. */
    suspend fun authMethods(server: ServerUrl): ApiResult<AuthMethods> {
        val outcome = execute(server) {
            method = HttpMethod.Get
            url(endpoint(server, "api/v1/auth/methods"))
        }
        return when (outcome) {
            is Sent.Failed -> ApiResult.Failure(outcome.error)
            // A server that does not know the route is not a Trailog server, or not at this path.
            is Sent.Response -> if (outcome.response.status == HttpStatusCode.NotFound) {
                ApiResult.Failure(ApiError.NotTrailog)
            } else {
                decode(outcome.response) { it.body<AuthMethods>() }
            }
        }
    }

    /** `POST /api/v1/auth/login`, then `/me`. On success the app is [AccountState.SignedIn]. */
    suspend fun signInWithPassword(server: ServerUrl, username: String, password: String): ApiResult<Account> {
        val outcome = execute(server) {
            method = HttpMethod.Post
            url(endpoint(server, "api/v1/auth/login"))
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(username, password, MOBILE))
        }
        return completeSignIn(server, outcome)
    }

    /**
     * Starts a browser sign-in through the server's identity provider: stores a fresh PKCE
     * verifier and state, moves to [AccountState.AwaitingBrowser], and returns the URL to open in
     * a Custom Tab — always [server]'s own `/api/v1/auth/oidc/start`. Null, and signed out with
     * [ApiError.Storage], if the verifier could not be stored securely.
     */
    suspend fun beginBrowserSignIn(server: ServerUrl): String? {
        val verifier = pkce.verifier()
        val state = pkce.state()
        val stored = withContext(io) {
            tokens.writePendingSignIn(PendingBrowserSignIn(server.value, state, verifier, clock()))
        }
        if (!stored) {
            _state.value = AccountState.SignedOut(server, SignedOutNotice.BrowserSignInFailed(ApiError.Storage))
            return null
        }
        _state.value = AccountState.AwaitingBrowser(server)
        return URLBuilder(endpoint(server, "api/v1/auth/oidc/start")).apply {
            parameters.append("clientType", MOBILE)
            parameters.append("redirectUri", redirectUri)
            parameters.append("codeChallenge", Pkce.challenge(verifier))
            parameters.append("codeChallengeMethod", "S256")
            parameters.append("state", state)
        }.buildString()
    }

    /** Abandons a browser sign-in. A redirect arriving later is then ignored. */
    suspend fun cancelBrowserSignIn(notice: SignedOutNotice? = null) {
        val pending = withContext(io) { tokens.readPendingSignIn().also { tokens.clearPendingSignIn() } }
        if (_state.value is AccountState.AwaitingBrowser) {
            val server = ServerUrl.fromStored(pending?.server) ?: lastServer()
            _state.value = AccountState.SignedOut(server, notice)
        }
    }

    /**
     * Handles the redirect back from the browser, `<redirectUri>?code=…&state=…` or `?error=…`.
     *
     * A redirect that does not carry the state of the sign-in this app started is dropped without
     * touching anything: any app can send this intent, and the state is how a forged or stale one
     * is told apart (ADR 0030). Returns null in that case, else the outcome, which is also
     * reflected in [state].
     */
    suspend fun completeBrowserSignIn(redirect: String): ApiResult<Account>? {
        val params = redirectParams(redirect) ?: return null
        val pending = withContext(io) { tokens.readPendingSignIn() } ?: return null
        if (!Pkce.matches(pending.state, params["state"])) return null

        // Single use, whatever happens next.
        withContext(io) { tokens.clearPendingSignIn() }
        val server = ServerUrl.fromStored(pending.server) ?: return fail(null, ApiError.SignedOut)

        if (clock() - pending.startedAt > PENDING_LIFETIME_MS) {
            return fail(server, ApiError.BrowserSignIn(EXPIRED))
        }
        params["error"]?.let { return fail(server, ApiError.BrowserSignIn(sanitiseCode(it))) }
        val code = params["code"]?.takeIf { it.isNotEmpty() }
            ?: return fail(server, ApiError.BrowserSignIn(INVALID_REQUEST))

        _state.value = AccountState.AwaitingBrowser(server, completing = true)
        val outcome = execute(server) {
            method = HttpMethod.Post
            url(endpoint(server, "api/v1/auth/oidc/exchange"))
            contentType(ContentType.Application.Json)
            setBody(OidcExchangeRequest(code, pending.verifier, MOBILE))
        }
        val result = completeSignIn(server, outcome)
        if (result is ApiResult.Failure) {
            _state.value = AccountState.SignedOut(server, SignedOutNotice.BrowserSignInFailed(result.error))
        }
        return result
    }

    /** [completeBrowserSignIn] in the session's own scope, for an Activity that may go away. */
    fun onBrowserRedirect(redirect: String) {
        scope.launch { completeBrowserSignIn(redirect) }
    }

    // ---- signed in -----------------------------------------------------------------------------

    /** Re-reads `/me`, so a display name changed on the server shows up here. */
    suspend fun refreshAccount(): ApiResult<Account> {
        val result = authorized(HttpMethod.Get, "api/v1/me") { it.body<Account>() }
        if (result is ApiResult.Success) {
            tokenLock.withLock {
                val current = _state.value
                if (current is AccountState.SignedIn) {
                    withContext(io) { prefs.account = result.value }
                    _state.value = current.copy(account = result.value)
                }
            }
        }
        return result
    }

    /**
     * Signs out: forgets the tokens and account locally, then tells the server with
     * `POST /api/v1/auth/logout` so the session cannot be used again. Local sign-out never waits
     * on the network and never fails; if the server cannot be reached, its session simply expires
     * unused.
     */
    suspend fun signOut() {
        val (server, retired) = tokenLock.withLock {
            val server = lastServer()
            val retired = withContext(io) {
                tokens.readTokens().also {
                    tokens.clearTokens()
                    tokens.clearPendingSignIn()
                    prefs.account = null
                }
            }
            _state.value = AccountState.SignedOut(server)
            server to retired
        }
        if (server != null && retired != null) logout(server, retired.refreshToken)
    }

    /** Clears the notice of a [AccountState.SignedOut] state once the user has seen it. */
    fun dismissNotice() {
        _state.update { if (it is AccountState.SignedOut) it.copy(notice = null) else it }
    }

    /**
     * Makes an authenticated request to the configured server and reads its response.
     *
     * [path] is relative to the server URL, e.g. `"api/v1/me"`. [configure] sets anything else —
     * method-specific body, headers, query parameters — and runs again for the retry after a
     * refresh, so it must not consume anything one-shot. It must not point the request at another
     * host; that is refused with an [IllegalArgumentException] before anything is sent.
     *
     * A 2xx response goes to [read]. Any other status becomes [ApiError.Http]; 401 after a refresh
     * as well. [ApiError.SignedOut] means there is no usable session.
     *
     * This is how every later API call is made, e.g. for sync:
     * ```
     * session.authorized(
     *     HttpMethod.Put,
     *     "api/v1/sync/activities/$id",
     *     configure = { contentType(ContentType.Application.Json); setBody(dto) },
     * ) { it.body<UploadResult>() }
     * ```
     */
    suspend fun <T> authorized(
        method: HttpMethod,
        path: String,
        configure: HttpRequestBuilder.() -> Unit = {},
        read: suspend (HttpResponse) -> T,
    ): ApiResult<T> {
        val (server, first) = withContext(io) {
            ServerUrl.fromStored(prefs.serverUrl) to tokens.readTokens()
        }
        if (server == null || first == null) return ApiResult.Failure(ApiError.SignedOut)

        val response = when (val outcome = sendAuthorized(server, first.accessToken, method, path, configure)) {
            is Sent.Failed -> return ApiResult.Failure(outcome.error)
            is Sent.Response -> outcome.response
        }
        if (response.status != HttpStatusCode.Unauthorized) return decode(response, read)

        val fresh = when (val refreshed = refreshAfter(server, first)) {
            is ApiResult.Failure -> return refreshed
            is ApiResult.Success -> refreshed.value
        }
        return when (val retry = sendAuthorized(server, fresh.accessToken, method, path, configure)) {
            is Sent.Failed -> ApiResult.Failure(retry.error)
            is Sent.Response -> decode(retry.response, read)
        }
    }

    // ---- internals -----------------------------------------------------------------------------

    private suspend fun loadState(): AccountState = withContext(io) {
        val server = ServerUrl.fromStored(prefs.serverUrl)
        val account = prefs.account
        val pair = tokens.readTokens()
        val pending = tokens.readPendingSignIn()?.takeIf { clock() - it.startedAt <= PENDING_LIFETIME_MS }
        when {
            server != null && account != null && pair != null -> AccountState.SignedIn(server, account)
            pending != null && ServerUrl.fromStored(pending.server) != null ->
                AccountState.AwaitingBrowser(ServerUrl.fromStored(pending.server)!!)
            else -> {
                // Half a session is no session. An account whose tokens are gone is the usual
                // case: the Keystore key was invalidated and the tokens could not be decrypted.
                if (pair != null || account != null) {
                    tokens.clearTokens()
                    prefs.account = null
                }
                AccountState.SignedOut(server, if (account != null) SignedOutNotice.SessionEnded else null)
            }
        }
    }

    private fun lastServer(): ServerUrl? = when (val s = _state.value) {
        is AccountState.SignedIn -> s.server
        is AccountState.AwaitingBrowser -> s.server
        is AccountState.SignedOut -> s.lastServer
        AccountState.Loading -> ServerUrl.fromStored(prefs.serverUrl)
    }

    /** Login or code exchange answered: store the tokens, fetch `/me`, and become signed in. */
    private suspend fun completeSignIn(server: ServerUrl, outcome: Sent): ApiResult<Account> {
        val response = when (outcome) {
            is Sent.Failed -> return ApiResult.Failure(outcome.error)
            is Sent.Response -> outcome.response
        }
        val pair = when (val issued = decode(response) { it.body<TokenResponse>() }) {
            is ApiResult.Failure -> return issued
            is ApiResult.Success -> issued.value.refreshToken?.let { TokenPair(issued.value.accessToken, it) }
                ?: return ApiResult.Failure(ApiError.NotTrailog)
        }

        val me = when (val sent = sendAuthorized(server, pair.accessToken, HttpMethod.Get, "api/v1/me") {}) {
            is Sent.Failed -> ApiResult.Failure(sent.error)
            is Sent.Response -> decode(sent.response) { it.body<Account>() }
        }
        if (me is ApiResult.Failure) {
            // A session the app cannot name is retired rather than kept half-built.
            logout(server, pair.refreshToken)
            return me
        }
        val account = (me as ApiResult.Success).value

        val stored = tokenLock.withLock {
            val stored = withContext(io) {
                tokens.writeTokens(pair).also { ok ->
                    tokens.clearPendingSignIn()
                    prefs.serverUrl = server.value
                    if (ok) prefs.account = account
                }
            }
            _state.value = if (stored) AccountState.SignedIn(server, account) else AccountState.SignedOut(server)
            stored
        }
        if (!stored) {
            // A session the app cannot keep is retired rather than left live on the server.
            logout(server, pair.refreshToken)
            return ApiResult.Failure(ApiError.Storage)
        }
        return me
    }

    /**
     * One refresh for any number of concurrent callers. A caller that finds the stored pair
     * already replaced since its request was sent uses the replacement instead of refreshing
     * again — spending a refresh token twice would be reuse, and the server would end the session.
     */
    private suspend fun refreshAfter(server: ServerUrl, stale: TokenPair): ApiResult<TokenPair> = tokenLock.withLock {
        val current = withContext(io) { tokens.readTokens() }
            ?: return@withLock ApiResult.Failure(ApiError.SignedOut)
        if (current.accessToken != stale.accessToken) return@withLock ApiResult.Success(current)

        val outcome = execute(server) {
            method = HttpMethod.Post
            url(endpoint(server, "api/v1/auth/refresh"))
            contentType(ContentType.Application.Json)
            setBody(RefreshRequest(current.refreshToken))
        }
        val response = when (outcome) {
            // Offline is not signed out: keep the tokens and let the caller retry later.
            is Sent.Failed -> return@withLock ApiResult.Failure(outcome.error)
            is Sent.Response -> outcome.response
        }
        if (response.status == HttpStatusCode.Unauthorized) {
            withContext(io) {
                tokens.clearTokens()
                prefs.account = null
            }
            _state.value = AccountState.SignedOut(server, SignedOutNotice.SessionEnded)
            return@withLock ApiResult.Failure(ApiError.SignedOut)
        }
        when (val issued = decode(response) { it.body<TokenResponse>() }) {
            is ApiResult.Failure -> issued
            is ApiResult.Success -> {
                val refreshToken = issued.value.refreshToken
                    ?: return@withLock ApiResult.Failure(ApiError.NotTrailog)
                val pair = TokenPair(issued.value.accessToken, refreshToken)
                if (withContext(io) { tokens.writeTokens(pair) }) {
                    ApiResult.Success(pair)
                } else {
                    // The old refresh token is spent and the new one cannot be kept: the session
                    // is lost either way, so end it on both sides.
                    withContext(io) {
                        tokens.clearTokens()
                        prefs.account = null
                    }
                    _state.value = AccountState.SignedOut(server, SignedOutNotice.SessionEnded)
                    logout(server, refreshToken)
                    ApiResult.Failure(ApiError.SignedOut)
                }
            }
        }
    }

    /** Best effort: the local sign-out has already happened. */
    private suspend fun logout(server: ServerUrl, refreshToken: String) {
        execute(server) {
            method = HttpMethod.Post
            url(endpoint(server, "api/v1/auth/logout"))
            contentType(ContentType.Application.Json)
            setBody(RefreshRequest(refreshToken))
        }
    }

    private suspend fun sendAuthorized(
        server: ServerUrl,
        accessToken: String,
        method: HttpMethod,
        path: String,
        configure: HttpRequestBuilder.() -> Unit,
    ): Sent = execute(server) {
        this.method = method
        url(endpoint(server, path))
        configure()
        bearerAuth(accessToken)
    }

    /**
     * Builds the request, refuses it unless it is for [server], and sends it. Exceptions become
     * [ApiError] values; cancellation is rethrown.
     */
    private suspend fun execute(server: ServerUrl, build: HttpRequestBuilder.() -> Unit): Sent {
        val request = HttpRequestBuilder().apply(build)
        val url = request.url
        require(server.sameOrigin(url.protocol.name, url.host, url.port)) {
            "Requests may only go to the configured server"
        }
        return try {
            Sent.Response(http.request(request))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Sent.Failed(e.toApiError())
        }
    }

    /** A 2xx response read by [reader], or the error status as [ApiError.Http]. */
    private suspend fun <T> decode(response: HttpResponse, reader: suspend (HttpResponse) -> T): ApiResult<T> {
        if (!response.status.isSuccess()) {
            val code = try {
                response.body<ErrorBody>().error
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            return ApiResult.Failure(ApiError.Http(response.status.value, code))
        }
        return try {
            ApiResult.Success(reader(response))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Failure(e.toApiError())
        }
    }

    private fun fail(server: ServerUrl?, error: ApiError): ApiResult<Account> {
        _state.value = AccountState.SignedOut(server ?: lastServer(), SignedOutNotice.BrowserSignInFailed(error))
        return ApiResult.Failure(error)
    }

    /** The query of a redirect to [redirectUri], or null if [redirect] is not one. */
    private fun redirectParams(redirect: String): Map<String, String>? {
        val uri = runCatching { URI(redirect) }.getOrNull() ?: return null
        val expected = URI(redirectUri)
        if (!uri.scheme.equals(expected.scheme, ignoreCase = true) || uri.rawPath != expected.rawPath) return null
        return uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { part ->
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            URLDecoder.decode(key, Charsets.UTF_8.name()) to URLDecoder.decode(value, Charsets.UTF_8.name())
        }
    }

    private sealed interface Sent {
        class Response(val response: HttpResponse) : Sent
        class Failed(val error: ApiError) : Sent
    }

    companion object {
        /** The server keeps a sign-in's state for 10 minutes (ADR 0030); so does the app. */
        const val PENDING_LIFETIME_MS = 10 * 60 * 1000L

        /** Error code for a browser sign-in that took longer than [PENDING_LIFETIME_MS]. */
        const val EXPIRED = "expired"

        private const val INVALID_REQUEST = "invalid_request"

        private val CODE = Regex("^[a-z_]{1,64}$")

        /** Only the server's own short codes reach the UI; anything else is a generic failure. */
        private fun sanitiseCode(code: String) = if (CODE.matches(code)) code else "idp_error"

        @Volatile private var instance: ServerSession? = null

        /** The process-wide session, shared by the UI, the redirect handler and (later) sync. */
        fun get(context: Context): ServerSession = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(context: Context) = ServerSession(
            // Opened lazily, on the session's IO dispatcher: creating the Keystore key is slow.
            tokens = DeferredTokenStore { EncryptedTokenStore(context) },
            prefs = SharedAccountPrefs(context),
            engine = defaultEngine(),
            redirectUri = redirectUriFor(context.packageName),
        )

        /** `io.github.martinzitka.trailog:/oauth2redirect`, or the `.debug` build's equivalent. */
        fun redirectUriFor(applicationId: String) = "$applicationId:/oauth2redirect"

        /** The server URL with [path] appended, e.g. `api/v1/me`. */
        internal fun endpoint(server: ServerUrl, path: String): Url =
            URLBuilder(server.value).apply { appendPathSegments(path) }.build()
    }
}

/** Maps a transport exception to a value. Never carries the exception's message. */
private fun Exception.toApiError(): ApiError = when (this) {
    is SSLException -> ApiError.Certificate
    is IOException -> if (hasCause<SSLException>()) ApiError.Certificate else ApiError.Network
    else -> ApiError.NotTrailog
}

private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean {
    var c: Throwable? = cause
    while (c != null) {
        if (c is T) return true
        c = c.cause
    }
    return false
}

/** Opens the real store on first use, so constructing the session never touches the Keystore. */
private class DeferredTokenStore(create: () -> TokenStore) : TokenStore {
    private val store by lazy(create)
    override fun readTokens() = store.readTokens()
    override fun writeTokens(tokens: TokenPair): Boolean = store.writeTokens(tokens)
    override fun clearTokens() = store.clearTokens()
    override fun readPendingSignIn() = store.readPendingSignIn()
    override fun writePendingSignIn(pending: PendingBrowserSignIn): Boolean = store.writePendingSignIn(pending)
    override fun clearPendingSignIn() = store.clearPendingSignIn()
}
