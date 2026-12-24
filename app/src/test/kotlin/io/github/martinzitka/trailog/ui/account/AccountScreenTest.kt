package io.github.martinzitka.trailog.ui.account

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.github.martinzitka.trailog.remote.Account
import io.github.martinzitka.trailog.remote.FakeAccountPrefs
import io.github.martinzitka.trailog.remote.FakeServer
import io.github.martinzitka.trailog.remote.FakeTokenStore
import io.github.martinzitka.trailog.remote.ServerSession
import io.github.martinzitka.trailog.remote.TokenPair
import io.github.martinzitka.trailog.ui.theme.TrailogTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Compose UI test for the Server account screen, under Robolectric, over a real [ServerSession]
 * and an in-memory server. The Custom Tab itself is a system activity and cannot run here; what
 * is covered is the screen's states, the https refusal, signing in and out, and navigation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountScreenTest {

    @get:Rule val composeRule = createComposeRule()

    private val server = FakeServer()
    private val tokens = FakeTokenStore()
    private val prefs = FakeAccountPrefs()

    private fun viewModel(): AccountViewModel {
        val session = ServerSession(
            tokens, prefs, server.engine, "io.github.martinzitka.trailog.debug:/oauth2redirect",
            Dispatchers.Unconfined, CoroutineScope(Dispatchers.Unconfined),
        )
        return AccountViewModel(session, SavedStateHandle())
    }

    private fun waitForText(text: String, substring: Boolean = false) = composeRule.waitUntil(timeoutMillis = 5_000) {
        composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun `signed out, the screen says signing in is optional and asks for a server`() {
        val vm = viewModel()
        composeRule.setContent { TrailogTheme { AccountScreen(vm, onBack = {}) } }

        waitForText("Trailog works fully without an account", substring = true)
        composeRule.onNodeWithText("Server address").assertIsDisplayed()
        composeRule.onNodeWithText("Continue").assertIsDisplayed()
    }

    @Test fun `an http address is refused on screen`() {
        val vm = viewModel()
        composeRule.setContent { TrailogTheme { AccountScreen(vm, onBack = {}) } }
        waitForText("Server address")

        composeRule.onNodeWithText("Server address").performTextInput("http://trailog.example.org")
        composeRule.onNodeWithText("Continue").performClick()

        waitForText("Only https:// addresses are accepted", substring = true)
        assertEquals(0, server.requests.size)
    }

    @Test fun `signing in with a password ends on the account, and signing out returns`() {
        val vm = viewModel()
        composeRule.setContent { TrailogTheme { AccountScreen(vm, onBack = {}) } }
        waitForText("Server address")

        composeRule.onNodeWithText("Server address").performTextInput(server.base)
        composeRule.onNodeWithText("Continue").performClick()
        waitForText("Sign in with Authentik")

        composeRule.onNodeWithText("Username").performTextInput("alice")
        composeRule.onNodeWithText("Password").performTextInput(server.password)
        composeRule.onNodeWithText("Sign in").performClick()

        waitForText("Signed in as Alice")
        composeRule.onNodeWithText("alice on ${server.base}").assertIsDisplayed()

        composeRule.onNodeWithText("Sign out").performScrollTo().performClick()
        waitForText("Server address")
        assertNull(tokens.tokens)
    }

    @Test fun `a stored session shows who is signed in, with the name the server has now`() {
        tokens.tokens = TokenPair("access-1", "refresh-1")
        prefs.serverUrl = server.base
        prefs.account = Account("u1", "alice", null, "user")
        val vm = viewModel()
        composeRule.setContent { TrailogTheme { AccountScreen(vm, onBack = {}) } }

        // The cached account has no display name; /me, asked on open, has one.
        waitForText("Signed in as Alice")
        assertEquals("Alice", prefs.account?.displayName)
    }

    @Test fun `without a display name the username stands in`() {
        server.account = """{"id":"u1","username":"alice","displayName":null,"role":"user"}"""
        tokens.tokens = TokenPair("access-1", "refresh-1")
        prefs.serverUrl = server.base
        prefs.account = Account("u1", "alice", null, "user")
        val vm = viewModel()
        composeRule.setContent { TrailogTheme { AccountScreen(vm, onBack = {}) } }

        waitForText("Signed in as alice")
    }

    @Test fun `opens from settings and the back arrow returns`() {
        lateinit var navController: NavHostController
        val vm = viewModel()
        composeRule.setContent {
            navController = rememberNavController()
            TrailogTheme {
                NavHost(navController = navController, startDestination = "settings") {
                    composable("settings") {
                        Button(onClick = { navController.navigate("account") }) { Text("To account") }
                    }
                    composable("account") {
                        AccountScreen(vm, onBack = { navController.popBackStack() })
                    }
                }
            }
        }

        composeRule.onNodeWithText("To account").performClick()
        composeRule.onNodeWithText("Server account").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Back to settings").performClick()
        composeRule.waitForIdle()

        assertEquals("settings", navController.currentDestination?.route)
    }
}
