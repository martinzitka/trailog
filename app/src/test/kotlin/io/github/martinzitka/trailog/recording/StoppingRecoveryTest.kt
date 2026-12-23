package io.github.martinzitka.trailog.recording

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.recording.RecordingState
import io.github.martinzitka.trailog.data.ActivityEntity
import io.github.martinzitka.trailog.data.RecordingSessionEntity
import io.github.martinzitka.trailog.data.TrailogDatabase
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Recovery of a session interrupted **mid-save**.
 *
 * This is a regression test for a wedge found on the developer's phone: a session left in
 * `STOPPING` since 2026-08-19 made the app permanently unable to record. Startup recovery
 * deliberately skipped that state ("leave it for the UI"), and the UI renders `STOPPING` as a
 * bare "Saving activity…" spinner with no actions — so nothing could ever clear it, across
 * restarts and reinstalls.
 *
 * The user has already confirmed the stop by the time a session reaches `STOPPING`, so the only
 * unfinished work is the save. Completing it is the recovery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoppingRecoveryTest {

    private lateinit var db: TrailogDatabase

    // Lazy, so a test that builds its own engine does not also leave this one's startup work
    // running on Dispatchers.IO against a database tearDown is about to close.
    private val engine by lazy {
        AndroidRecordingEngine(ApplicationProvider.getApplicationContext(), db)
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrailogDatabase::class.java,
        )
            // Run queries on the calling thread rather than Room's own pool, so a test dispatcher
            // controls *all* the engine's background work. Without this, advanceUntilIdle()
            // returns while a query is still in flight on Room's thread, and an ordering test
            // passes without testing anything.
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `a session interrupted mid-save is finalised on startup`() = runTest {
        db.activityDao().upsert(activity())
        db.recordingSessionDao().upsert(session(RecordingState.STOPPING))

        engine.recoverInterruptedSession()

        assertNull("the session row must be gone", db.recordingSessionDao().active())
        assertNull("nothing may still be recording", engine.session.value)
    }

    @Test
    fun `finalising tolerates an activity row that is already gone`() = runTest {
        // Exactly the state found on the device: deleting an activity from History removes the
        // activity and its points but leaves the session row behind, so recovery meets a session
        // pointing at nothing. It must still clear the session rather than throw.
        db.recordingSessionDao().upsert(session(RecordingState.STOPPING))

        engine.recoverInterruptedSession()

        assertNull(db.recordingSessionDao().active())
        assertNull(engine.session.value)
    }

    @Test
    fun `a session awaiting the user's decision is left alone`() = runTest {
        // RECOVERING is not a dead end: the Record screen offers Resume and Finish, so the
        // choice belongs to the user and recovery must not pre-empt it.
        db.activityDao().upsert(activity())
        db.recordingSessionDao().upsert(session(RecordingState.RECOVERING))

        engine.recoverInterruptedSession()

        assertEquals(ACTIVITY_ID, db.recordingSessionDao().active()?.activityId)
        assertEquals(RecordingState.RECOVERING, engine.session.value?.state)
    }

    @Test
    fun `the startup mirror never overwrites what recovery decided`() = runTest {
        // Regression: the engine's init block mirrors the stored session into memory on a
        // background coroutine that nothing ordered against recovery. On a slow machine it read a
        // STOPPING row, lost the race to recovery finalising it, then wrote the stale session back
        // over recovery's null — "Saving activity…" for a save that had already finished. That
        // race is what made the test above fail on CI and pass locally.
        //
        // A real race cannot be staged deterministically, so this holds the mirror back until
        // recovery has finished and then changes the stored state underneath it. A mirror that
        // still acts after recovery picks the row up; one that stands down, as it must, does not.
        db.activityDao().upsert(activity())
        db.recordingSessionDao().upsert(session(RecordingState.STOPPING))
        val held = AndroidRecordingEngine(
            ApplicationProvider.getApplicationContext(),
            db,
            StandardTestDispatcher(testScheduler),
        )

        held.recoverInterruptedSession()
        db.recordingSessionDao().upsert(session(RecordingState.STOPPING))
        advanceUntilIdle()

        assertNull("recovery's result must stand", held.session.value)
    }

    private fun activity() = ActivityEntity(
        id = ACTIVITY_ID,
        type = ActivityType.CYCLING.name,
        name = "",
        notes = null,
        startTime = START,
        createdAt = START,
        updatedAt = START,
    )

    private fun session(state: RecordingState) = RecordingSessionEntity(
        activityId = ACTIVITY_ID,
        type = ActivityType.CYCLING.name,
        state = state.name,
        startTime = START,
        currentSegmentIndex = 0,
        heartbeat = START + 110_000,
    )

    private companion object {
        const val ACTIVITY_ID = "01a019c7-0fb5-7e30-a52e-b39db0c642b8"
        const val START = 1_787_138_871_221L
    }
}
