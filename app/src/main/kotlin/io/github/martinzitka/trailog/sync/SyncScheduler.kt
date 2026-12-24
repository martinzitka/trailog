package io.github.martinzitka.trailog.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * "Something changed locally; sync soon." Called after an activity is saved, edited, imported or
 * deleted, and after sign-in. Fire and forget: it schedules, it never syncs inline, so the caller
 * (a ViewModel, the recording engine) is never held up by the network.
 */
fun interface SyncRequester {
    fun requestSync()

    companion object {
        /** Does nothing: for code paths and tests that have no scheduler. */
        val NONE = SyncRequester {}
    }
}

/**
 * Schedules sync with WorkManager (ADR 0034).
 *
 * - **On demand**: unique one-time work, appended after a run that is already going, so an edit
 *   made during a run is still sent by the run after it. Not expedited: expedited work needs a
 *   foreground notification on Android 11 and older, and nothing about sync is urgent — the phone
 *   already holds everything.
 * - **Periodic**: every [PERIODIC_HOURS] hours while signed in, to pick up what other devices
 *   changed and to retry what failed. Local changes do not wait for it; they request a run.
 *
 * Both need a connected network, and back off exponentially from [BACKOFF_SECONDS] when a run
 * asks to be retried (no network after all, the server down).
 *
 * The work itself is [SyncWorker]. Whether there is anything to do, and whether the user is
 * signed in at all, is the worker's decision, not the scheduler's.
 */
class WorkManagerSync(context: Context) : SyncRequester {

    private val appContext = context.applicationContext

    override fun requestSync() {
        val manager = manager() ?: return
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        manager.enqueueUniqueWork(ONE_TIME_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Ensures the periodic run is scheduled. Idempotent: an existing schedule is kept as it is. */
    fun schedulePeriodic() {
        val manager = manager() ?: return
        val request = PeriodicWorkRequestBuilder<SyncWorker>(PERIODIC_HOURS, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        manager.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Signed out: nothing to sync with, so no reason to wake the phone. */
    fun cancelAll() {
        val manager = manager() ?: return
        manager.cancelUniqueWork(PERIODIC_WORK)
        manager.cancelUniqueWork(ONE_TIME_WORK)
    }

    /**
     * WorkManager initialises itself at app startup through its startup provider, so this is
     * always non-null in the app. The JVM tests that exercise code which requests a sync do not
     * set WorkManager up; there, requesting a sync does nothing rather than throwing.
     */
    private fun manager(): WorkManager? =
        if (WorkManager.isInitialized()) WorkManager.getInstance(appContext) else null

    companion object {
        const val ONE_TIME_WORK = "trailog-sync"
        const val PERIODIC_WORK = "trailog-sync-periodic"

        /**
         * Six hours. Every local change requests its own run, so the period only bounds how late
         * an edit made on *another* device shows up here, and how soon a failed run is retried
         * after its backoff gives up. A few times a day is plenty for that and costs almost
         * nothing in battery: a run with nothing to do is one small request.
         */
        const val PERIODIC_HOURS = 6L

        /** First retry delay; WorkManager doubles it per attempt, up to its five-hour cap. */
        const val BACKOFF_SECONDS = 30L

        private val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
    }
}
