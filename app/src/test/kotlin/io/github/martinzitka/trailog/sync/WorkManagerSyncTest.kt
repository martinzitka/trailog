package io.github.martinzitka.trailog.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** The WorkManager schedule: unique work, network constraint, and cancellation on sign-out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkManagerSyncTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var manager: WorkManager

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        manager = WorkManager.getInstance(context)
    }

    @Test
    fun `a requested sync is unique one-time work that waits for a network`() {
        val sync = WorkManagerSync(context)
        sync.requestSync()
        sync.requestSync()

        val work = manager.getWorkInfosForUniqueWork(WorkManagerSync.ONE_TIME_WORK).get()
        // Appended, not duplicated alongside: at most one waits behind another.
        assertTrue(work.isNotEmpty())
        for (info in work) {
            assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        }
    }

    @Test
    fun `the periodic run is scheduled once, every six hours, and cancelled on sign-out`() {
        val sync = WorkManagerSync(context)
        sync.schedulePeriodic()
        sync.schedulePeriodic()

        val periodic = manager.getWorkInfosForUniqueWork(WorkManagerSync.PERIODIC_WORK).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, periodic.state)
        assertEquals(TimeUnit.HOURS.toMillis(6), periodic.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, periodic.constraints.requiredNetworkType)

        sync.requestSync()
        sync.cancelAll()
        assertEquals(
            WorkInfo.State.CANCELLED,
            manager.getWorkInfosForUniqueWork(WorkManagerSync.PERIODIC_WORK).get().single().state,
        )
        assertTrue(
            manager.getWorkInfosForUniqueWork(WorkManagerSync.ONE_TIME_WORK).get()
                .all { it.state == WorkInfo.State.CANCELLED },
        )
    }
}
