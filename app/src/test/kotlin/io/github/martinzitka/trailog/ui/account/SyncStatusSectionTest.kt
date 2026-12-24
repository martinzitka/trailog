package io.github.martinzitka.trailog.ui.account

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import io.github.martinzitka.trailog.data.ConflictedActivity
import io.github.martinzitka.trailog.data.SyncErrorCodes
import io.github.martinzitka.trailog.remote.Account
import io.github.martinzitka.trailog.remote.FakeAccountPrefs
import io.github.martinzitka.trailog.remote.FakeServer
import io.github.martinzitka.trailog.remote.FakeTokenStore
import io.github.martinzitka.trailog.remote.ServerSession
import io.github.martinzitka.trailog.remote.TokenPair
import io.github.martinzitka.trailog.sync.SyncOverview
import io.github.martinzitka.trailog.sync.SyncRunErrors
import io.github.martinzitka.trailog.ui.format.Formatter
import io.github.martinzitka.trailog.ui.theme.TrailogTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Compose UI test for the sync status section, alone and inside the Server account screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncStatusSectionTest {

    @get:Rule val composeRule = createComposeRule()

    @Test fun `loading says so`() {
        composeRule.setContent { TrailogTheme { SyncStatusSection(SyncStatusUiState.Loading, onSyncNow = {}) } }
        composeRule.onNodeWithText("Reading the sync status…").assertIsDisplayed()
    }

    @Test fun `never synced, nothing waiting`() {
        composeRule.setContent {
            TrailogTheme { SyncStatusSection(SyncStatusUiState.Ready(SyncOverview(), requested = false), onSyncNow = {}) }
        }
        composeRule.onNodeWithText("Not synced yet").assertIsDisplayed()
        composeRule.onNodeWithText("Every finished activity is on the server.").assertIsDisplayed()
        composeRule.onNodeWithText("Sync now").assertIsEnabled()
    }

    @Test fun `the status shows time, pending, failures, the error and conflicts, and sync now works`() {
        var taps = 0
        val overview = SyncOverview(
            lastSuccessAt = LAST,
            pendingUploads = 2,
            failed = 1,
            lastError = SyncRunErrors.NETWORK,
            conflicts = listOf(
                ConflictedActivity("id-1", "Morning ride", "CYCLING", START, SyncErrorCodes.CONTENT_CONFLICT),
                ConflictedActivity("id-2", "", "RUNNING", START, SyncErrorCodes.HASH_MISMATCH),
            ),
        )
        composeRule.setContent {
            TrailogTheme { SyncStatusSection(SyncStatusUiState.Ready(overview, requested = false), onSyncNow = { taps++ }) }
        }

        val format = Formatter()
        composeRule.onNodeWithText("Last synced ${format.dateTime(LAST)}").assertIsDisplayed()
        composeRule.onNodeWithText("2 activities waiting to upload").assertIsDisplayed()
        composeRule.onNodeWithText("1 activity couldn’t be synced. It will be tried again.").assertIsDisplayed()
        composeRule.onNodeWithText("couldn’t reach the server", substring = true).assertIsDisplayed()

        composeRule.onNodeWithText("Sync now").performClick()
        assertEquals(1, taps)

        composeRule.onNodeWithText("2 activities in conflict").assertExists()
        composeRule.onNodeWithContentDescription("Conflict").assertExists()
        composeRule.onNodeWithText("Morning ride · ${format.dateTime(START)}").assertExists()
        // An unnamed activity is called by its type, as everywhere else.
        composeRule.onNodeWithText("Running · ${format.dateTime(START)}").assertExists()
        composeRule.onNodeWithText("its copy does not match", substring = true).assertExists()
    }

    @Test fun `while a run is going or requested, sync now is disabled`() {
        composeRule.setContent {
            TrailogTheme {
                SyncStatusSection(SyncStatusUiState.Ready(SyncOverview(running = true), requested = false), onSyncNow = {})
            }
        }
        composeRule.onNodeWithText("Syncing…").assertIsDisplayed()
        composeRule.onNodeWithText("Sync now").assertIsNotEnabled()
    }

    @Test fun `signed in, the account screen shows the sync section`() {
        val server = FakeServer()
        val session = ServerSession(
            FakeTokenStore(TokenPair("access-1", "refresh-1")),
            FakeAccountPrefs(server.base, Account("u1", "alice", "Alice", "user")),
            server.engine, "io.github.martinzitka.trailog.debug:/oauth2redirect",
            Dispatchers.Unconfined, CoroutineScope(Dispatchers.Unconfined),
        )
        val account = AccountViewModel(session, SavedStateHandle())
        var requested = 0
        val sync = SyncStatusViewModel(flowOf(SyncOverview(pendingUploads = 1))) { requested++ }
        composeRule.setContent { TrailogTheme { AccountScreen(account, onBack = {}, syncStatus = sync) } }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("1 activity waiting to upload").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Sync now").performScrollTo().performClick()
        assertEquals(1, requested)
        composeRule.onNodeWithText("Sync will start as soon as", substring = true).assertExists()
    }

    private companion object {
        const val LAST = 1_766_000_000_000L
        const val START = 1_765_000_000_000L
    }
}
