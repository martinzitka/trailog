package io.github.martinzitka.trailog.ui.account

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import io.github.martinzitka.trailog.R
import io.github.martinzitka.trailog.remote.Account
import io.github.martinzitka.trailog.remote.ApiError
import io.github.martinzitka.trailog.remote.AuthMethods
import io.github.martinzitka.trailog.remote.FakeAccountPrefs
import io.github.martinzitka.trailog.remote.FakeServer
import io.github.martinzitka.trailog.remote.FakeTokenStore
import io.github.martinzitka.trailog.remote.OidcMethod
import io.github.martinzitka.trailog.remote.ServerSession
import io.github.martinzitka.trailog.remote.ServerUrl
import io.github.martinzitka.trailog.remote.SignedOutNotice
import io.github.martinzitka.trailog.remote.TokenPair
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [AccountViewModel] over a real [ServerSession] talking to an in-memory server, so each state the
 * screen can show is reached the way the app reaches it. No Robolectric: the ViewModel holds no
 * Android types.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountViewModelTest {

    private val server = FakeServer()
    private val serverUrl = (ServerUrl.parse(server.base) as ServerUrl.Parsed.Valid).url
    private val tokens = FakeTokenStore()
    private val prefs = FakeAccountPrefs()
    private val alice = Account("u1", "alice", "Alice", "user")

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    /**
     * Owns every ViewModel a test makes, so tearDown can cancel their scopes while the test Main
     * dispatcher is still installed: the in-memory server answers on its own thread, and a call
     * still in flight when a test ends must not resume into the next test.
     */
    private val store = ViewModelStore()
    private var created = 0

    @After fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    private fun TestScope.viewModel(saved: SavedStateHandle = SavedStateHandle()): Pair<AccountViewModel, ServerSession> {
        val io = UnconfinedTestDispatcher(testScheduler)
        val session = ServerSession(tokens, prefs, server.engine, REDIRECT, io, CoroutineScope(io))
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = AccountViewModel(session, saved) as T
        }
        val vm = ViewModelProvider(store, factory)["vm-${created++}", AccountViewModel::class.java]
        return vm to session
    }

    private suspend fun ReceiveTurbine<AccountUiState>.awaitState(predicate: (AccountUiState) -> Boolean): AccountUiState {
        while (true) {
            val item = awaitItem()
            if (predicate(item)) return item
        }
    }

    private fun signedIn(access: String = "access-1") {
        tokens.tokens = TokenPair(access, "refresh-1")
        prefs.serverUrl = serverUrl.value
        prefs.account = alice
    }

    // ---- no server ----

    @Test fun `with nothing stored the first step asks for a server`() = runTest {
        val (vm, _) = viewModel()
        vm.uiState.test {
            assertEquals(AccountUiState.EnterServer(""), awaitState { it is AccountUiState.EnterServer })
        }
    }

    @Test fun `the last server is prefilled`() = runTest {
        prefs.serverUrl = serverUrl.value
        val (vm, _) = viewModel()
        vm.uiState.test {
            assertEquals(serverUrl.value, (awaitState { it is AccountUiState.EnterServer } as AccountUiState.EnterServer).serverInput)
        }
    }

    // ---- https validation ----

    @Test fun `an http address is refused with the reason and nothing is sent`() = runTest {
        val (vm, _) = viewModel()
        vm.uiState.test {
            awaitState { it is AccountUiState.EnterServer }
            vm.onServerInputChange("http://trailog.example.org")
            vm.checkServer()
            val state = awaitState { (it as? AccountUiState.EnterServer)?.problem != null } as AccountUiState.EnterServer
            assertEquals(ServerProblem.Invalid(ServerUrl.Problem.NOT_HTTPS), state.problem)
            assertEquals(R.string.account_server_not_https, state.problem!!.message().res)
        }
        assertTrue(server.requests.isEmpty())
    }

    @Test fun `a malformed address is refused`() = runTest {
        val (vm, _) = viewModel()
        vm.onServerInputChange("https://user@host")
        vm.checkServer()
        vm.uiState.test {
            val state = awaitState { (it as? AccountUiState.EnterServer)?.problem != null } as AccountUiState.EnterServer
            assertEquals(ServerProblem.Invalid(ServerUrl.Problem.MALFORMED), state.problem)
        }
    }

    // ---- methods ----

    @Test fun `checking the server shows progress, then its sign-in methods`() = runTest {
        val (vm, _) = viewModel()
        vm.uiState.test {
            awaitState { it is AccountUiState.EnterServer }
            vm.onServerInputChange("trailog.example.org")
            vm.checkServer()
            assertEquals(AccountUiState.CheckingServer(serverUrl), awaitState { it !is AccountUiState.EnterServer })
            val chosen = awaitState { it is AccountUiState.ChooseMethod } as AccountUiState.ChooseMethod
            assertEquals(AuthMethods(password = true, oidc = OidcMethod("Authentik")), chosen.methods)
            assertEquals(serverUrl, chosen.server)
        }
    }

    @Test fun `an unreachable server returns to the first step with the error`() = runTest {
        server.offline = true
        val (vm, _) = viewModel()
        vm.onServerInputChange(server.base)
        vm.checkServer()
        vm.uiState.test {
            val state = awaitState { (it as? AccountUiState.EnterServer)?.problem != null } as AccountUiState.EnterServer
            assertEquals(ServerProblem.Unreachable(ApiError.Network), state.problem)
        }
    }

    @Test fun `a server offering no sign-in method says so`() = runTest {
        server.methods = """{"password":false,"oidc":null}"""
        val (vm, _) = viewModel()
        vm.onServerInputChange(server.base)
        vm.checkServer()
        vm.uiState.test {
            val state = awaitState { (it as? AccountUiState.EnterServer)?.problem != null } as AccountUiState.EnterServer
            assertEquals(ServerProblem.NoSignInMethods, state.problem)
        }
    }

    // ---- password ----

    @Test fun `a wrong password shows the error and keeps the form`() = runTest {
        val (vm, _) = viewModel()
        vm.onServerInputChange(server.base)
        vm.checkServer()
        vm.uiState.test {
            awaitState { it is AccountUiState.ChooseMethod }
            vm.onUsernameChange("alice")
            vm.onPasswordChange("wrong")
            vm.signInWithPassword()
            val state = awaitState { (it as? AccountUiState.ChooseMethod)?.error != null } as AccountUiState.ChooseMethod
            assertEquals(ApiError.Http(401, "invalid_credentials"), state.error)
            assertEquals(R.string.account_error_credentials, state.error!!.message().res)
            assertEquals("alice", state.username)
            assertEquals(false, state.signingIn)
        }
    }

    @Test fun `a correct password signs in and forgets the password`() = runTest {
        val (vm, _) = viewModel()
        vm.onServerInputChange(server.base)
        vm.checkServer()
        vm.uiState.test {
            awaitState { it is AccountUiState.ChooseMethod }
            vm.onUsernameChange("alice")
            vm.onPasswordChange(server.password)
            vm.signInWithPassword()
            assertEquals(AccountUiState.SignedIn(serverUrl, alice), awaitState { it is AccountUiState.SignedIn })
        }
        assertEquals("", vm.password.value)
    }

    @Test fun `the password is never put in saved state`() = runTest {
        val saved = SavedStateHandle()
        val (vm, _) = viewModel(saved)
        vm.onServerInputChange(server.base)
        vm.onUsernameChange("alice")
        vm.onPasswordChange("hunter2hunter2")
        assertTrue(saved.keys().none { saved.get<Any>(it) == "hunter2hunter2" })
        assertEquals(server.base, saved.get<String>("server_input"))
    }

    // ---- browser ----

    @Test fun `the identity provider button opens the server's start route and waits`() = runTest {
        val (vm, _) = viewModel()
        vm.onServerInputChange(server.base)
        vm.checkServer()
        vm.uiState.test {
            awaitState { it is AccountUiState.ChooseMethod }
            vm.openBrowser.test {
                vm.startBrowserSignIn()
                val url = Url(awaitItem())
                assertEquals("trailog.example.org", url.host)
                assertEquals("/api/v1/auth/oidc/start", url.encodedPath)
            }
            assertEquals(AccountUiState.AwaitingBrowser(serverUrl, completing = false), awaitState { it is AccountUiState.AwaitingBrowser })
        }
    }

    @Test fun `the redirect completes the sign-in`() = runTest {
        val (vm, session) = viewModel()
        vm.onServerInputChange(server.base)
        vm.checkServer()
        vm.uiState.test {
            awaitState { it is AccountUiState.ChooseMethod }
            vm.startBrowserSignIn()
            awaitState { it is AccountUiState.AwaitingBrowser }
            val pending = tokens.pending!!
            server.boundVerifier = pending.verifier
            session.completeBrowserSignIn("$REDIRECT?code=${server.loginCode}&state=${pending.state}")
            assertEquals(AccountUiState.SignedIn(serverUrl, alice), awaitState { it is AccountUiState.SignedIn })
        }
    }

    @Test fun `no browser on the device ends the sign-in with a reason`() = runTest {
        val (vm, _) = viewModel()
        vm.onServerInputChange(server.base)
        vm.checkServer()
        vm.uiState.test {
            awaitState { it is AccountUiState.ChooseMethod }
            vm.startBrowserSignIn()
            awaitState { it is AccountUiState.AwaitingBrowser }
            vm.onBrowserUnavailable()
            val state = awaitState { it !is AccountUiState.AwaitingBrowser }
            val notice = when (state) {
                is AccountUiState.ChooseMethod -> state.notice
                is AccountUiState.EnterServer -> state.notice
                else -> null
            }
            assertEquals(SignedOutNotice.BrowserSignInFailed(ApiError.BrowserSignIn(AccountViewModel.NO_BROWSER)), notice)
        }
        assertNull(tokens.pending)
    }

    @Test fun `cancelling the browser sign-in goes back to the methods`() = runTest {
        val (vm, _) = viewModel()
        vm.onServerInputChange(server.base)
        vm.checkServer()
        vm.uiState.test {
            awaitState { it is AccountUiState.ChooseMethod }
            vm.startBrowserSignIn()
            awaitState { it is AccountUiState.AwaitingBrowser }
            vm.cancelBrowserSignIn()
            assertTrue(awaitState { it !is AccountUiState.AwaitingBrowser } is AccountUiState.ChooseMethod)
        }
    }

    // ---- signed in, and out ----

    @Test fun `a stored session shows the account`() = runTest {
        signedIn()
        val (vm, _) = viewModel()
        vm.uiState.test {
            assertEquals(AccountUiState.SignedIn(serverUrl, alice), awaitState { it is AccountUiState.SignedIn })
        }
    }

    @Test fun `signing out returns to the first step with the server kept`() = runTest {
        signedIn()
        val (vm, _) = viewModel()
        vm.uiState.test {
            awaitState { it is AccountUiState.SignedIn }
            vm.signOut()
            val state = awaitState { it is AccountUiState.EnterServer } as AccountUiState.EnterServer
            assertEquals(serverUrl.value, state.serverInput)
            assertNull(state.notice)
        }
        assertNull(tokens.tokens)
    }

    @Test fun `a session ended on the server signs out with a notice`() = runTest {
        // The stored access token has expired and the refresh token was revoked elsewhere: the
        // ViewModel's /me refresh on open finds out.
        signedIn(access = "expired")
        server.refreshRejected = true
        val (vm, _) = viewModel()
        vm.uiState.test {
            val state = awaitState { it is AccountUiState.EnterServer } as AccountUiState.EnterServer
            assertEquals(SignedOutNotice.SessionEnded, state.notice)
            assertEquals(serverUrl.value, state.serverInput)
            vm.dismissNotice()
            assertNull((awaitState { (it as? AccountUiState.EnterServer)?.notice == null } as AccountUiState.EnterServer).notice)
        }
        assertNull(tokens.tokens)
    }

    @Test fun `after process death on the methods step the methods are fetched again`() = runTest {
        val saved = SavedStateHandle(mapOf("server_input" to server.base, "method_step_server" to server.base))
        val (vm, _) = viewModel(saved)
        vm.uiState.test {
            assertTrue(awaitState { it is AccountUiState.ChooseMethod } is AccountUiState.ChooseMethod)
        }
    }

    private companion object {
        const val REDIRECT = "io.github.martinzitka.trailog.debug:/oauth2redirect"
    }
}
