package io.github.martinzitka.trailog.recording

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.recording.RecordingState
import io.github.martinzitka.trailog.core.recording.RecoveryDecision
import io.github.martinzitka.trailog.data.ActivityEntity
import io.github.martinzitka.trailog.data.RawPointEntity
import io.github.martinzitka.trailog.data.RecordingSessionEntity
import io.github.martinzitka.trailog.data.TrailogDatabase
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The user is told what recovery did with an interrupted recording, for each branch of
 * CLAUDE.md's recovery table, and the interrupted-session question can be answered from its
 * notification.
 *
 * Found on the developer's phone: all three branches recovered the data correctly, but none told
 * the user — a ride over the three-hour line was saved without a word.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecoveryNotificationTest {

    private lateinit var db: TrailogDatabase
    private val notifier = RecordingNotifier()

    /**
     * Every engine runs its background work on the test's own scheduler, so `runTest` drains it
     * before tearDown closes the database. Left on Dispatchers.IO, it outlives the test and fails
     * whichever test runs next.
     */
    private fun TestScope.newEngine() = AndroidRecordingEngine(
        ApplicationProvider.getApplicationContext(),
        db,
        StandardTestDispatcher(testScheduler),
        notifier,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrailogDatabase::class.java,
        )
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `a short gap resumes and tells the user`() = runTest {
        val engine = newEngine()
        interruptedFor(5.minutes)

        engine.reconcileServiceRestart()
        advanceUntilIdle()

        assertEquals(RecordingState.RECORDING, engine.session.value?.state)
        val call = notifier.calls.single()
        assertEquals("resumed", call.kind)
        assertAbout(5.minutes, call.gap)
        val report = engine.recoveryReport.value!!
        assertEquals(RecoveryDecision.ResumeIntoNewSegment, report.decision)
        assertAbout(5.minutes, report.gap)
    }

    @Test
    fun `a medium gap asks, and reports nothing until answered`() = runTest {
        val engine = newEngine()
        interruptedFor(60.minutes)

        engine.reconcileServiceRestart()
        advanceUntilIdle()

        assertEquals(RecordingState.RECOVERING, engine.session.value?.state)
        val call = notifier.calls.single()
        assertEquals("awaiting", call.kind)
        assertEquals(ACTIVITY_ID, call.activityId)
        assertAbout(60.minutes, call.gap)
        assertNull("a question is not a report", engine.recoveryReport.value)
    }

    @Test
    fun `a long gap saves the activity and tells the user`() = runTest {
        val engine = newEngine()
        interruptedFor(4.hours)

        engine.reconcileServiceRestart()
        advanceUntilIdle()

        assertNull(engine.session.value)
        assertNull(db.recordingSessionDao().active())
        assertEquals("finalised", notifier.calls.single().kind)
        assertEquals(RecoveryDecision.FinalizeAutomatically, engine.recoveryReport.value?.decision)
    }

    @Test
    fun `dismissing the report clears it`() = runTest {
        val engine = newEngine()
        interruptedFor(4.hours)
        engine.reconcileServiceRestart()
        advanceUntilIdle()

        engine.dismissRecoveryReport()

        assertNull(engine.recoveryReport.value)
    }

    @Test
    fun `finish from the notification saves the activity and withdraws the question`() = runTest {
        val engine = newEngine()
        interruptedFor(60.minutes)
        engine.reconcileServiceRestart()
        advanceUntilIdle()

        val acted = engine.answerPrompt(ACTIVITY_ID, resume = false)
        advanceUntilIdle()

        assertTrue(acted)
        assertNull(engine.session.value)
        assertNull(db.recordingSessionDao().active())
        assertEquals("clear", notifier.calls.last().kind)
    }

    @Test
    fun `finish from the notification works in a fresh process`() = runTest {
        val engine = newEngine()
        // The action can arrive after the process was killed: recovery has not run yet, and the
        // stored session is already RECOVERING from the earlier process's decision.
        db.activityDao().upsert(activity())
        db.recordingSessionDao().upsert(session(RecordingState.RECOVERING))

        val acted = engine.answerPrompt(ACTIVITY_ID, resume = false)
        advanceUntilIdle()

        assertTrue(acted)
        assertNull(db.recordingSessionDao().active())
    }

    @Test
    fun `resume from the notification opens a new segment and withdraws the question`() = runTest {
        val engine = newEngine()
        interruptedFor(60.minutes)
        engine.reconcileServiceRestart()
        advanceUntilIdle()

        val acted = engine.answerPrompt(ACTIVITY_ID, resume = true)
        advanceUntilIdle()

        assertTrue(acted)
        assertEquals(RecordingState.RECORDING, engine.session.value?.state)
        assertEquals(1, engine.session.value?.currentSegmentIndex)
        assertEquals("clear", notifier.calls.last().kind)
    }

    @Test
    fun `a stale notification does nothing but withdraw itself`() = runTest {
        val engine = newEngine()
        interruptedFor(60.minutes)
        engine.reconcileServiceRestart()
        advanceUntilIdle()

        val acted = engine.answerPrompt(OTHER_ID, resume = false)

        assertFalse(acted)
        assertEquals("the real question is still open", RecordingState.RECOVERING, engine.session.value?.state)
        assertEquals("clear", notifier.calls.last().kind)
    }

    @Test
    fun `an answer with nothing to recover does nothing`() = runTest {
        val engine = newEngine()
        assertFalse(engine.answerPrompt(ACTIVITY_ID, resume = true))
        assertNull(engine.session.value)
    }

    @Test
    fun `answering in the app withdraws the notification too`() = runTest {
        val engine = newEngine()
        interruptedFor(60.minutes)
        engine.reconcileServiceRestart()
        advanceUntilIdle()

        engine.finish()
        advanceUntilIdle()

        assertEquals("clear", notifier.calls.last().kind)
    }

    // ---- fixtures ----

    /** An activity that was RECORDING when the process died, with its last fix [gap] ago. */
    private suspend fun interruptedFor(gap: Duration) {
        val lastFix = System.currentTimeMillis() - gap.inWholeMilliseconds
        db.activityDao().upsert(activity())
        db.recordingSessionDao().upsert(session(RecordingState.RECORDING, start = lastFix - 60_000))
        db.rawPointDao().insertAll(
            listOf(lastFix - 1_000, lastFix).map { time ->
                RawPointEntity(
                    activityId = ACTIVITY_ID,
                    segmentIndex = 0,
                    time = time,
                    recordedAt = time,
                    latitude = 50.0,
                    longitude = 14.0,
                    altitude = null,
                    accuracy = 5.0,
                    speed = null,
                    bearing = null,
                    pressure = null,
                )
            },
        )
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

    private fun session(state: RecordingState, start: Long = START) = RecordingSessionEntity(
        activityId = ACTIVITY_ID,
        type = ActivityType.CYCLING.name,
        state = state.name,
        startTime = start,
        currentSegmentIndex = 0,
        heartbeat = null,
    )

    /** The gap is measured against the real clock, so allow for the test's own running time. */
    private fun assertAbout(expected: Duration, actual: Duration?) {
        requireNotNull(actual)
        assertTrue("expected about $expected, was $actual", actual >= expected && actual < expected + 30.seconds)
    }

    private data class Call(val kind: String, val activityId: String? = null, val gap: Duration? = null)

    private class RecordingNotifier : RecoveryNotifier {
        val calls = mutableListOf<Call>()
        override fun resumed(activityId: String, gap: Duration) {
            calls += Call("resumed", activityId, gap)
        }
        override fun awaitingAnswer(activityId: String, gap: Duration) {
            calls += Call("awaiting", activityId, gap)
        }
        override fun finalised(activityId: String, gap: Duration) {
            calls += Call("finalised", activityId, gap)
        }
        override fun clear() {
            calls += Call("clear")
        }
    }

    private companion object {
        const val ACTIVITY_ID = "01a019c7-0fb5-7e30-a52e-b39db0c642b8"
        const val OTHER_ID = "01a019c7-0fb5-7e30-a52e-b39db0c642b9"
        const val START = 1_787_138_871_221L
    }
}
