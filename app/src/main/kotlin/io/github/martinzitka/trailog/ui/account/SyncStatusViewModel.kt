package io.github.martinzitka.trailog.ui.account

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import io.github.martinzitka.trailog.R
import io.github.martinzitka.trailog.data.SyncErrorCodes
import io.github.martinzitka.trailog.sync.SyncController
import io.github.martinzitka.trailog.sync.SyncOverview
import io.github.martinzitka.trailog.sync.SyncRunErrors
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/** What the sync section of the Server account screen renders. */
sealed interface SyncStatusUiState {
    /** The status has not been read from the database yet. Brief. */
    data object Loading : SyncStatusUiState

    /**
     * @param requested "Sync now" was tapped and no run has finished since; the run may be waiting
     *   for a network connection.
     */
    data class Ready(val overview: SyncOverview, val requested: Boolean) : SyncStatusUiState
}

/**
 * The sync status shown while signed in: when the last sync finished, what is waiting to upload,
 * why the last run stopped if it did, the activities in conflict, and a "Sync now" button.
 *
 * Holds no state of its own beyond whether a requested run is still outstanding; everything else is
 * read from the database, where sync keeps it, so it survives rotation and process death as is.
 */
class SyncStatusViewModel(
    overview: Flow<SyncOverview>,
    private val requestSync: () -> Unit,
) : ViewModel() {

    /** Set while a requested run is outstanding: the last attempt time when it was requested. */
    private val requested = MutableStateFlow<Pending?>(null)

    @Volatile private var latest: SyncOverview? = null

    val uiState: StateFlow<SyncStatusUiState> = combine(
        overview.onEach { o ->
            latest = o
            // A run has started and finished since the request: its attempt time moved on, and
            // nothing is running any more.
            requested.update { pending ->
                if (pending != null && !o.running && o.lastAttemptAt != pending.lastAttemptAt) null else pending
            }
        },
        requested,
    ) { o, pending -> SyncStatusUiState.Ready(o, requested = pending != null) as SyncStatusUiState }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), SyncStatusUiState.Loading)

    /** Requests a run now. It starts as soon as there is a network connection. */
    fun syncNow() {
        requested.value = Pending(latest?.lastAttemptAt)
        requestSync()
    }

    private data class Pending(val lastAttemptAt: Long?)

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L

        fun factory(context: Context): ViewModelProvider.Factory {
            val appContext = context.applicationContext
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
                    val controller = SyncController.get(appContext)
                    return SyncStatusViewModel(controller.overview, controller::requestSync) as T
                }
            }
        }
    }
}

/** The sentence for why the last sync run stopped. Pure, so it is unit-tested without Compose. */
fun syncRunErrorMessage(code: String): Message = when (code) {
    SyncRunErrors.NETWORK -> Message(R.string.sync_error_network)
    SyncRunErrors.CERTIFICATE -> Message(R.string.account_error_certificate)
    SyncRunErrors.NOT_TRAILOG -> Message(R.string.account_error_not_trailog)
    SyncRunErrors.SIGNED_OUT -> Message(R.string.sync_error_signed_out)
    SyncRunErrors.SERVER -> Message(R.string.sync_error_server)
    SyncRunErrors.RATE_LIMITED -> Message(R.string.sync_error_rate_limited)
    SyncRunErrors.INVALID_CURSOR -> Message(R.string.sync_error_invalid_cursor)
    else -> Message(R.string.sync_error_refused)
}

/** The sentence for why an activity is in conflict. */
fun syncConflictMessage(code: String?): Message = when (code) {
    SyncErrorCodes.HASH_MISMATCH -> Message(R.string.sync_conflict_hash_mismatch)
    else -> Message(R.string.sync_conflict_content)
}
