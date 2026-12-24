package io.github.martinzitka.trailog.ui.account

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import io.github.martinzitka.trailog.R
import io.github.martinzitka.trailog.data.SyncErrorCodes
import io.github.martinzitka.trailog.sync.SyncOverview
import io.github.martinzitka.trailog.sync.SyncRunErrors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** [SyncStatusViewModel] over a hand-driven status flow. No Robolectric: it holds no Android types. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncStatusViewModelTest {

    private val overview = MutableStateFlow<SyncOverview?>(null)
    private var requests = 0

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private suspend fun ReceiveTurbine<SyncStatusUiState>.awaitReady(): SyncStatusUiState.Ready {
        while (true) {
            val item = awaitItem()
            if (item is SyncStatusUiState.Ready) return item
        }
    }

    private fun viewModel() = SyncStatusViewModel(overview.filterNotNull()) { requests++ }

    @Test fun `loading until the status is read, then the status as it is`() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            assertEquals(SyncStatusUiState.Loading, awaitItem())
            val status = SyncOverview(lastSuccessAt = 5_000, pendingUploads = 2)
            overview.value = status
            assertEquals(SyncStatusUiState.Ready(status, requested = false), awaitItem())
        }
    }

    @Test fun `sync now requests a run and shows it as requested until one has run`() = runTest {
        val vm = viewModel()
        overview.value = SyncOverview(lastAttemptAt = 1_000)
        vm.uiState.test {
            awaitReady()
            vm.syncNow()
            assertEquals(1, requests)
            assertTrue((awaitItem() as SyncStatusUiState.Ready).requested)

            overview.value = SyncOverview(running = true, lastAttemptAt = 2_000)
            assertTrue((awaitItem() as SyncStatusUiState.Ready).requested)

            overview.value = SyncOverview(running = false, lastAttemptAt = 2_000, lastSuccessAt = 3_000)
            var done: SyncStatusUiState.Ready
            do {
                done = awaitItem() as SyncStatusUiState.Ready
            } while (done.overview.lastSuccessAt == null)
            assertFalse(done.requested)
            assertEquals(3_000L, done.overview.lastSuccessAt)
        }
    }

    @Test fun `a request stays outstanding while no run has happened, as when offline`() = runTest {
        val vm = viewModel()
        overview.value = SyncOverview(lastAttemptAt = 1_000, pendingUploads = 1)
        vm.uiState.test {
            awaitReady()
            vm.syncNow()
            assertTrue((awaitItem() as SyncStatusUiState.Ready).requested)
            // Something else changed (an edit), but no run started: still waiting.
            overview.value = SyncOverview(lastAttemptAt = 1_000, pendingUploads = 2)
            assertTrue((awaitItem() as SyncStatusUiState.Ready).requested)
        }
    }

    @Test fun `every run error and conflict code has a sentence`() {
        assertEquals(R.string.sync_error_network, syncRunErrorMessage(SyncRunErrors.NETWORK).res)
        assertEquals(R.string.account_error_certificate, syncRunErrorMessage(SyncRunErrors.CERTIFICATE).res)
        assertEquals(R.string.account_error_not_trailog, syncRunErrorMessage(SyncRunErrors.NOT_TRAILOG).res)
        assertEquals(R.string.sync_error_signed_out, syncRunErrorMessage(SyncRunErrors.SIGNED_OUT).res)
        assertEquals(R.string.sync_error_server, syncRunErrorMessage(SyncRunErrors.SERVER).res)
        assertEquals(R.string.sync_error_rate_limited, syncRunErrorMessage(SyncRunErrors.RATE_LIMITED).res)
        assertEquals(R.string.sync_error_invalid_cursor, syncRunErrorMessage(SyncRunErrors.INVALID_CURSOR).res)
        assertEquals(R.string.sync_error_refused, syncRunErrorMessage(SyncRunErrors.REFUSED).res)
        assertEquals(R.string.sync_error_refused, syncRunErrorMessage("something new").res)
        assertEquals(R.string.sync_conflict_hash_mismatch, syncConflictMessage(SyncErrorCodes.HASH_MISMATCH).res)
        assertEquals(R.string.sync_conflict_content, syncConflictMessage(SyncErrorCodes.CONTENT_CONFLICT).res)
        assertEquals(R.string.sync_conflict_content, syncConflictMessage(SyncErrorCodes.FEED_CONFLICT).res)
    }
}
