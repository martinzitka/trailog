package io.github.martinzitka.trailog.ui.account

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import io.github.martinzitka.trailog.remote.Account
import io.github.martinzitka.trailog.remote.AccountState
import io.github.martinzitka.trailog.remote.ApiError
import io.github.martinzitka.trailog.remote.ApiResult
import io.github.martinzitka.trailog.remote.AuthMethods
import io.github.martinzitka.trailog.remote.ServerSession
import io.github.martinzitka.trailog.remote.ServerUrl
import io.github.martinzitka.trailog.remote.SignedOutNotice
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the Server account screen renders. */
sealed interface AccountUiState {

    data object Loading : AccountUiState

    /** Step one: which server. [notice] says why the user is signed out, when that matters. */
    data class EnterServer(
        val serverInput: String,
        val problem: ServerProblem? = null,
        val notice: SignedOutNotice? = null,
    ) : AccountUiState

    /** Asking the server which sign-in methods it offers. */
    data class CheckingServer(val server: ServerUrl) : AccountUiState

    /** Step two: password and/or the server's identity provider, whichever it offers. */
    data class ChooseMethod(
        val server: ServerUrl,
        val methods: AuthMethods,
        val username: String,
        val signingIn: Boolean = false,
        val error: ApiError? = null,
        val notice: SignedOutNotice? = null,
    ) : AccountUiState

    /** The browser is open at the identity provider; [completing] once the redirect is back. */
    data class AwaitingBrowser(val server: ServerUrl, val completing: Boolean) : AccountUiState

    data class SignedIn(val server: ServerUrl, val account: Account) : AccountUiState
}

/** Why the entered server cannot be used. */
sealed interface ServerProblem {
    data class Invalid(val problem: ServerUrl.Problem) : ServerProblem
    data class Unreachable(val error: ApiError) : ServerProblem

    /** The server answered but offers neither password nor identity-provider sign-in. */
    data object NoSignInMethods : ServerProblem
}

/**
 * The Server account screen: choose a server, sign in to it, see who is signed in, sign out.
 *
 * Everything about the session itself belongs to [ServerSession], which this observes. This holds
 * only the form: what was typed, which step the user is on, and the last error. The server address
 * and username go in [SavedStateHandle] so they survive process death; **the password does not** —
 * saved state is written to disk by the system, and a password has no business there. It lives in
 * this ViewModel's memory only, which survives rotation, and is dropped after a sign-in.
 *
 * Signing in is optional, always. Nothing else in the app reads this state to decide whether it may
 * work (CLAUDE.md, local-first).
 */
class AccountViewModel(
    private val session: ServerSession,
    private val savedState: SavedStateHandle,
) : ViewModel() {

    private val form = MutableStateFlow(
        Form(
            serverInput = savedState[KEY_SERVER_INPUT] ?: "",
            username = savedState[KEY_USERNAME] ?: "",
        ),
    )

    private val _password = MutableStateFlow("")

    /** The password being typed. Memory only; see the class comment. */
    val password: StateFlow<String> = _password.asStateFlow()

    private val browserRequests = Channel<String>(Channel.BUFFERED)

    /** URLs to open in a Custom Tab. Each is the configured server's own `/oidc/start`. */
    val openBrowser: Flow<String> = browserRequests.receiveAsFlow()

    val uiState: StateFlow<AccountUiState> = combine(session.state, form, ::toUiState)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            toUiState(session.state.value, form.value),
        )

    init {
        viewModelScope.launch {
            var refreshed = false
            session.state.collect { state ->
                when (state) {
                    is AccountState.SignedOut -> if (form.value.serverInput.isBlank()) {
                        state.lastServer?.let { setServerInput(it.value) }
                    }
                    is AccountState.SignedIn -> {
                        _password.value = ""
                        form.update { it.copy(step = Step.Entering, signingIn = false, signInError = null) }
                        savedState[KEY_STEP_SERVER] = null
                        // Once per screen: picks up a display name changed on the server, and
                        // finds out early if the session has ended.
                        if (!refreshed) {
                            refreshed = true
                            launch { session.refreshAccount() }
                        }
                    }
                    else -> Unit
                }
            }
        }
        // After process death on the method step, ask the server again rather than dropping the
        // user back to the first step.
        ServerUrl.fromStored(savedState[KEY_STEP_SERVER])?.let { checkServer(it) }
    }

    // ---- step one ----

    fun onServerInputChange(text: String) {
        setServerInput(text)
        form.update { it.copy(serverProblem = null) }
    }

    /** Validates the address (https only) and asks the server how to sign in. */
    fun checkServer() {
        when (val parsed = ServerUrl.parse(form.value.serverInput)) {
            is ServerUrl.Parsed.Invalid -> form.update { it.copy(serverProblem = ServerProblem.Invalid(parsed.problem)) }
            is ServerUrl.Parsed.Valid -> {
                setServerInput(parsed.url.value)
                checkServer(parsed.url)
            }
        }
    }

    private fun checkServer(server: ServerUrl) {
        session.dismissNotice()
        form.update { it.copy(step = Step.Checking(server), serverProblem = null, signInError = null) }
        viewModelScope.launch {
            val problem: ServerProblem? = when (val result = session.authMethods(server)) {
                is ApiResult.Failure -> ServerProblem.Unreachable(result.error)
                is ApiResult.Success -> if (!result.value.password && result.value.oidc == null) {
                    ServerProblem.NoSignInMethods
                } else {
                    form.update { it.copy(step = Step.Methods(server, result.value)) }
                    savedState[KEY_STEP_SERVER] = server.value
                    null
                }
            }
            if (problem != null) form.update { it.copy(step = Step.Entering, serverProblem = problem) }
        }
    }

    /** Back from the method step to the address. */
    fun changeServer() {
        _password.value = ""
        savedState[KEY_STEP_SERVER] = null
        form.update { it.copy(step = Step.Entering, signInError = null, signingIn = false) }
    }

    // ---- step two ----

    fun onUsernameChange(text: String) {
        savedState[KEY_USERNAME] = text
        form.update { it.copy(username = text, signInError = null) }
    }

    fun onPasswordChange(text: String) {
        _password.value = text
        form.update { it.copy(signInError = null) }
    }

    fun signInWithPassword() {
        val step = form.value.step as? Step.Methods ?: return
        val username = form.value.username.trim()
        val password = _password.value
        if (username.isEmpty() || password.isEmpty() || form.value.signingIn) return
        session.dismissNotice()
        form.update { it.copy(signingIn = true, signInError = null) }
        viewModelScope.launch {
            val result = session.signInWithPassword(step.server, username, password)
            if (result is ApiResult.Failure) {
                form.update { it.copy(signingIn = false, signInError = result.error) }
            }
        }
    }

    /** Starts the identity-provider sign-in; the URL to open arrives on [openBrowser]. */
    fun startBrowserSignIn() {
        val step = form.value.step as? Step.Methods ?: return
        if (step.methods.oidc == null) return
        session.dismissNotice()
        form.update { it.copy(signInError = null) }
        viewModelScope.launch {
            session.beginBrowserSignIn(step.server)?.let { browserRequests.send(it) }
        }
    }

    /** No browser could be opened; the sign-in cannot proceed. */
    fun onBrowserUnavailable() {
        viewModelScope.launch {
            session.cancelBrowserSignIn(SignedOutNotice.BrowserSignInFailed(ApiError.BrowserSignIn(NO_BROWSER)))
        }
    }

    fun cancelBrowserSignIn() {
        viewModelScope.launch { session.cancelBrowserSignIn() }
    }

    // ---- signed in ----

    fun signOut() {
        viewModelScope.launch { session.signOut() }
    }

    fun dismissNotice() = session.dismissNotice()

    // ---- internals ----

    private fun setServerInput(text: String) {
        savedState[KEY_SERVER_INPUT] = text
        form.update { it.copy(serverInput = text) }
    }

    private fun toUiState(state: AccountState, form: Form): AccountUiState = when (state) {
        AccountState.Loading -> AccountUiState.Loading
        is AccountState.SignedIn -> AccountUiState.SignedIn(state.server, state.account)
        is AccountState.AwaitingBrowser -> AccountUiState.AwaitingBrowser(state.server, state.completing)
        is AccountState.SignedOut -> when (val step = form.step) {
            Step.Entering -> AccountUiState.EnterServer(form.serverInput, form.serverProblem, state.notice)
            is Step.Checking -> AccountUiState.CheckingServer(step.server)
            is Step.Methods -> AccountUiState.ChooseMethod(
                server = step.server,
                methods = step.methods,
                username = form.username,
                signingIn = form.signingIn,
                error = form.signInError,
                notice = state.notice,
            )
        }
    }

    private data class Form(
        val serverInput: String,
        val username: String,
        val step: Step = Step.Entering,
        val serverProblem: ServerProblem? = null,
        val signingIn: Boolean = false,
        val signInError: ApiError? = null,
    )

    private sealed interface Step {
        data object Entering : Step
        data class Checking(val server: ServerUrl) : Step
        data class Methods(val server: ServerUrl, val methods: AuthMethods) : Step
    }

    companion object {
        /** [ApiError.BrowserSignIn] code for a device with no browser to open. */
        const val NO_BROWSER = "no_browser"

        private const val KEY_SERVER_INPUT = "server_input"
        private const val KEY_USERNAME = "username"
        private const val KEY_STEP_SERVER = "method_step_server"
        private const val STOP_TIMEOUT_MS = 5_000L

        fun factory(context: Context): ViewModelProvider.Factory {
            val appContext = context.applicationContext
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                    AccountViewModel(ServerSession.get(appContext), extras.createSavedStateHandle()) as T
            }
        }
    }
}
