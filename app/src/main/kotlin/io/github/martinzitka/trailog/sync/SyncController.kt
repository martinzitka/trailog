package io.github.martinzitka.trailog.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.martinzitka.trailog.data.ConflictedActivity
import io.github.martinzitka.trailog.data.TrailogDatabase
import io.github.martinzitka.trailog.remote.AccountState
import io.github.martinzitka.trailog.remote.ServerSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** What the sync status section shows. Times are epoch millis; nothing is formatted here. */
data class SyncOverview(
    val running: Boolean = false,
    val lastSuccessAt: Long? = null,
    /** When the last run started; moves on with every run, successful or not. */
    val lastAttemptAt: Long? = null,
    /** Why the last run stopped early ([SyncRunErrors]), or null if it did not. */
    val lastError: String? = null,
    /** Finished activities with an upload or a metadata edit still to send. */
    val pendingUploads: Int = 0,
    /** Activities that failed to upload or download, conflicts aside. Retried automatically. */
    val failed: Int = 0,
    val conflicts: List<ConflictedActivity> = emptyList(),
)

/** The sync status as a flow over the database and the engine. */
fun syncOverview(db: TrailogDatabase, running: StateFlow<Boolean>): Flow<SyncOverview> {
    val dao = db.syncDao()
    return combine(
        running,
        dao.metaFlow(),
        dao.pendingUploadCountFlow(),
        dao.failedCountFlow(),
        dao.conflictsFlow(),
    ) { isRunning, meta, pending, failed, conflicts ->
        SyncOverview(
            running = isRunning,
            lastSuccessAt = meta?.lastSuccessAt,
            lastAttemptAt = meta?.lastAttemptAt,
            lastError = meta?.lastError,
            pendingUploads = pending,
            failed = failed,
            conflicts = conflicts,
        )
    }
}

/** The account [state] as a sync identity, or null when there is nobody to sync as. */
fun SyncIdentity.Companion.of(state: AccountState): SyncIdentity? =
    (state as? AccountState.SignedIn)?.let { SyncIdentity(it.server.value, it.account.id) }

/**
 * The process-wide sync wiring: one [SyncEngine] over the app database and the [ServerSession],
 * and the WorkManager schedule kept in step with the account.
 *
 * While signed in, the periodic run is scheduled, and a run is requested right after a sign-in. When signed out, the
 * schedule is cancelled and the sync state is unbound from the old server (ADR 0034): a later
 * sign-in, to the same server or another, starts from a clean slate and never inherits markers
 * that belonged to someone else.
 */
class SyncController private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val db = TrailogDatabase.get(appContext)
    private val session = ServerSession.get(appContext)
    private val scheduler = WorkManagerSync(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val engine = SyncEngine(
        api = SyncApi(session),
        db = db,
        identity = { SyncIdentity.of(session.state.first { it !is AccountState.Loading }) },
    )

    val overview: Flow<SyncOverview> = syncOverview(db, engine.running)

    /** Asks for a run now (subject to network). */
    fun requestSync() = scheduler.requestSync()

    init {
        scope.launch {
            var previous: AccountState = AccountState.Loading
            session.state.collect { state ->
                when (state) {
                    is AccountState.SignedIn -> {
                        scheduler.schedulePeriodic()
                        // Just signed in: sync now rather than at the next period. Not when the
                        // process merely started signed in — that is a scheduled run already.
                        if (previous is AccountState.SignedOut || previous is AccountState.AwaitingBrowser) {
                            scheduler.requestSync()
                        }
                    }
                    is AccountState.SignedOut -> {
                        scheduler.cancelAll()
                        engine.unbind()
                    }
                    AccountState.Loading, is AccountState.AwaitingBrowser -> Unit
                }
                previous = state
            }
        }
    }

    companion object {
        @Volatile private var instance: SyncController? = null

        fun get(context: Context): SyncController = instance ?: synchronized(this) {
            instance ?: SyncController(context).also { instance = it }
        }
    }
}

/**
 * One sync run in the background. Retried with WorkManager's backoff when the run stopped for a
 * reason that may pass (no network, server down); otherwise finished, and the next scheduled or
 * requested run tries again. Signed out, it does nothing at all.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        when (val result = SyncController.get(applicationContext).engine.sync()) {
            is SyncResult.Stopped -> if (result.retry) Result.retry() else Result.success()
            SyncResult.NotSignedIn, is SyncResult.Completed -> Result.success()
        }
}
