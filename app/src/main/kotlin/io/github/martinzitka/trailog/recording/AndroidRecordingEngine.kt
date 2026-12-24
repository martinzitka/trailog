package io.github.martinzitka.trailog.recording

import android.content.Context
import android.util.Log
import io.github.martinzitka.trailog.core.id.Uuid7
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.core.model.RawPoint
import io.github.martinzitka.trailog.core.recording.IllegalRecordingTransition
import io.github.martinzitka.trailog.core.recording.RecordingCommand
import io.github.martinzitka.trailog.core.recording.RecordingEngine
import io.github.martinzitka.trailog.core.recording.RecordingSession
import io.github.martinzitka.trailog.core.recording.RecordingState
import io.github.martinzitka.trailog.core.recording.RecoveryDecision
import io.github.martinzitka.trailog.core.recording.RecoveryPolicy
import io.github.martinzitka.trailog.core.recording.RecoveryReport
import io.github.martinzitka.trailog.data.ActivityEntity
import io.github.martinzitka.trailog.data.ActivityRepository
import io.github.martinzitka.trailog.data.TrailogDatabase
import io.github.martinzitka.trailog.data.toDomain
import io.github.martinzitka.trailog.data.toEntity
import io.github.martinzitka.trailog.sync.SyncRequester
import io.github.martinzitka.trailog.sync.WorkManagerSync
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.time.Duration

/**
 * The Android implementation of [RecordingEngine]. It owns the durable session and raw-point
 * writes; the [RecordingForegroundService] is the platform mechanism that produces fixes and
 * hands each one to [record]. Both live in the same process, so this singleton is the single
 * point of truth in memory, backed by Room on disk.
 *
 * The correctness-critical policy — the five-state machine, "resume always opens a new segment",
 * and the gap-based recovery decision — lives in `:core` and is unit-tested there. This class is
 * the wiring: it maps to Room, starts and stops the service, and drives recovery on startup.
 *
 * No coordinates are ever logged (CLAUDE.md).
 */
class AndroidRecordingEngine internal constructor(
    private val appContext: Context,
    db: TrailogDatabase,
    /** Where background database work runs. Only a test passes anything but the default. */
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Tells the user what recovery did. Tests pass a recording fake. */
    private val notifier: RecoveryNotifier = NotificationRecoveryNotifier(appContext),
    /**
     * Told when an activity is finalised, so sync uploads it (ADR 0034). Only scheduled: nothing
     * here waits on the network, and an unfinished recording is never offered to sync.
     */
    private val syncRequester: SyncRequester = WorkManagerSync(appContext),
) : RecordingEngine {

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val points = db.rawPointDao()
    private val sessions = db.recordingSessionDao()
    private val activities = db.activityDao()
    private val repository = ActivityRepository(db)

    private val _session = MutableStateFlow<RecordingSession?>(null)
    override val session: StateFlow<RecordingSession?> = _session.asStateFlow()

    private val _recoveryReport = MutableStateFlow<RecoveryReport?>(null)
    override val recoveryReport: StateFlow<RecoveryReport?> = _recoveryReport.asStateFlow()

    override fun dismissRecoveryReport() {
        _recoveryReport.value = null
    }

    /**
     * True while the foreground service is alive in this process. Lets [reconcileOnAppOpen]
     * tell "recording right now" from "was recording, process died" without a heartbeat guess,
     * since the app is single-process.
     */
    @Volatile
    var serviceRunning: Boolean = false
        private set

    private val recoveryMutex = Mutex()

    @Volatile
    private var startupRecoveryDone = false

    init {
        // Mirror any persisted session into memory on process (re)start, so the UI has the state
        // before startup recovery gets to it.
        //
        // It takes the recovery lock and stands down once recovery has run. Unordered, this
        // coroutine could read a STOPPING row, lose the race to recovery finalising and deleting
        // it, and then write that stale session back over recovery's null: the app showed
        // "Saving activity…" for a save that had already finished. Recovery loads the session from
        // the database itself, so once it has run this has nothing to add.
        scope.launch {
            recoveryMutex.withLock {
                if (startupRecoveryDone) return@withLock
                _session.value = sessions.active()?.toDomain()
            }
        }
    }

    // ---- commands -------------------------------------------------------------------------

    override fun start(type: ActivityType) {
        _session.value?.let { throw IllegalRecordingTransition(it.state, RecordingCommand.START) }
        val now = Clock.System.now()
        val fresh = RecordingSession.start(Uuid7.generate(now.toEpochMilliseconds()), type, now)
        persist(fresh)
        // The activity's metadata row exists from the first moment of recording; its stats
        // cache is filled by the recompute path when the activity is finalised. The name is
        // empty until the user sets one (a display name is derived at the render edge).
        val startMillis = now.toEpochMilliseconds()
        scope.launch {
            activities.upsert(
                ActivityEntity(
                    id = fresh.activityId.toString(),
                    type = type.name,
                    name = "",
                    notes = null,
                    startTime = startMillis,
                    createdAt = startMillis,
                    updatedAt = startMillis,
                ),
            )
        }
        Log.i(TAG, "start: new session, type=$type")
        RecordingForegroundService.start(appContext)
    }

    override fun pause() {
        advance(RecordingCommand.PAUSE)
        Log.i(TAG, "pause")
        // The service stays foreground but idles GPS; capture stops because state != RECORDING.
        RecordingForegroundService.applyState(appContext)
    }

    override fun resume() {
        // A manual resume opens a new segment, exactly like a recovery (ADR 0008).
        advance(RecordingCommand.RESUME) { it.startNewSegment() }
        Log.i(TAG, "resume: new segment")
        RecordingForegroundService.applyState(appContext)
    }

    override fun requestStop() {
        advance(RecordingCommand.REQUEST_STOP)
        Log.i(TAG, "requestStop")
    }

    override fun finish() {
        val activityId = endSession() ?: return
        scope.launch { clearFinalisedSession(activityId) }
    }

    /**
     * The in-memory half of [finish]: validates the transition, drops the session and stops the
     * service. Returns the finished activity's id, or null if there was no session. The caller
     * owns the durable half, [clearFinalisedSession].
     */
    private fun endSession(): String? {
        val current = _session.value ?: return null
        // Validates STOPPING/RECOVERING -> IDLE; throws for anything else.
        current.apply(RecordingCommand.FINALIZE)
        // Finishing from RECOVERING answers the interrupted-session question.
        if (current.state == RecordingState.RECOVERING) notifier.clear()
        _session.value = null
        Log.i(TAG, "finish: session cleared")
        RecordingForegroundService.stop(appContext)
        return current.activityId.toString()
    }

    /**
     * The durable half of finalising: drop the session row and fill the statistics cache from
     * the raw points now the activity is complete.
     *
     * Separated from [finish] so the recovery path can *await* it. Recovery that reported
     * success while the delete was still in flight would leave the window it exists to close —
     * a second interruption before the row is gone puts the app straight back into the wedge.
     *
     * Both steps tolerate an activity that no longer exists. Deleting a recording takes its
     * session row with it, so that is no longer the ordinary way to produce one — but a session
     * pointing at nothing is still a state recovery must survive rather than throw on.
     */
    private suspend fun clearFinalisedSession(activityId: String) {
        sessions.delete(activityId)
        repository.recompute(activityId)
        syncRequester.requestSync()
    }

    override fun recoverResume() {
        advance(RecordingCommand.RECOVER_RESUME) { it.startNewSegment() }
        notifier.clear()
        Log.i(TAG, "recoverResume: new segment")
        RecordingForegroundService.start(appContext)
    }

    /**
     * Answers the interrupted-session question from its notification: [resume] it into a new
     * segment, or finish and save it. Returns whether anything was done.
     *
     * The notification can outlive the question — the user may already have answered it in the
     * app, or started another recording since — and its action may arrive in a fresh process. So
     * this first runs startup recovery (a no-op if it already ran), then acts only if a session is
     * still awaiting an answer and it is the one the notification was about. A stale notification
     * is withdrawn and does nothing else.
     *
     * [resume] starts the foreground service, so it must be called with the app in the
     * foreground; the notification routes Resume through the Activity for exactly that reason.
     * Finishing awaits the save itself rather than launching it, because its caller is a
     * broadcast receiver whose process may be killed as soon as it returns.
     */
    suspend fun answerPrompt(activityId: String, resume: Boolean): Boolean {
        runStartupRecovery(startServiceOnResume = false)
        val awaiting = _session.value?.takeIf {
            it.state == RecordingState.RECOVERING && it.activityId.toString() == activityId
        }
        if (awaiting == null) {
            notifier.clear()
            return false
        }
        if (resume) {
            recoverResume()
        } else {
            endSession()?.let { clearFinalisedSession(it) }
        }
        return true
    }

    override fun record(point: RawPoint) {
        val current = _session.value ?: return
        if (current.state != RecordingState.RECORDING) return
        val stamped = point.copy(segmentIndex = current.currentSegmentIndex)
        _session.value = current.withFixAt(point.time)
        val recordedAt = Clock.System.now().toEpochMilliseconds()
        scope.launch {
            points.insert(stamped.toEntity(current.activityId.toString(), recordedAt))
        }
    }

    // ---- service liveness & heartbeat -----------------------------------------------------

    fun onServiceCreated() {
        serviceRunning = true
    }

    fun onServiceDestroyed() {
        serviceRunning = false
    }

    /** Persist a liveness heartbeat. Called periodically by the service while it is alive. */
    fun heartbeat() {
        val current = _session.value ?: return
        val beat = current.withHeartbeatAt(Clock.System.now())
        _session.value = beat
        scope.launch { sessions.upsert(beat.toEntity()) }
    }

    // ---- recovery -------------------------------------------------------------------------

    override fun recoverInterruptedSession(): RecoveryDecision? =
        runBlocking { reconcileServiceRestart() }

    /**
     * Recovery triggered by the app being opened. If a live recording service is running in this
     * process there is nothing to recover; otherwise applies the recovery policy once per process.
     */
    fun reconcileOnAppOpen() {
        scope.launch {
            if (serviceRunning) {
                _session.value = sessions.active()?.toDomain()
                return@launch
            }
            runStartupRecovery(startServiceOnResume = true)
        }
    }

    /**
     * Recovery triggered by the service (re)starting — a START_STICKY restart or a boot. Always
     * evaluates the policy: a restart after a gap must open a new segment, never append to the
     * old one. Returns the decision so the caller (service/boot receiver) can act on it.
     */
    suspend fun reconcileServiceRestart(): RecoveryDecision? =
        runStartupRecovery(startServiceOnResume = false)

    private suspend fun runStartupRecovery(startServiceOnResume: Boolean): RecoveryDecision? =
        recoveryMutex.withLock {
            if (startupRecoveryDone) return@withLock null
            val entity = sessions.active()
            if (entity == null) {
                _session.value = null
                startupRecoveryDone = true
                return@withLock null
            }
            val persisted = entity.toDomain()
            _session.value = persisted

            if (persisted.state == RecordingState.STOPPING) {
                // Interrupted mid-save. The user already confirmed the stop, so the only
                // unfinished work is the save itself — finish it rather than wait for a UI
                // that has no action for this state.
                //
                // Deferring instead is what stranded the app: STOPPING renders as a bare
                // "Saving activity…" spinner, so a crash or an OEM kill during finalisation
                // made recording impossible forever, across restarts and reinstalls. Every
                // other interrupted state either recovers automatically or offers the user a
                // choice; this one had neither.
                //
                // Re-running finalisation is safe. It clears the session row and rebuilds the
                // stats cache from raw points, both idempotent, and it tolerates an activity
                // row that is already gone.
                Log.i(TAG, "recovery: session was mid-save; completing finalisation")
                // Validates STOPPING -> IDLE; throws for anything else.
                persisted.apply(RecordingCommand.FINALIZE)
                _session.value = null
                clearFinalisedSession(persisted.activityId.toString())
                RecordingForegroundService.stop(appContext)
                startupRecoveryDone = true
                return@withLock null
            }

            if (!persisted.isInterrupted()) {
                // RECOVERING: the UI offers Resume and Finish, so the user decides.
                startupRecoveryDone = true
                return@withLock null
            }

            val now = Clock.System.now()
            val lastFix = points.maxTime(persisted.activityId.toString())
                ?.let { Instant.fromEpochMilliseconds(it) }
                ?: persisted.startTime
            val decision = RecoveryPolicy.decide(lastFix, now)
            val gap = (now - lastFix).coerceAtLeast(Duration.ZERO)
            val activityId = persisted.activityId.toString()
            Log.i(TAG, "recovery: gap decides $decision")

            // Route through the state machine: interrupted -> RECOVERING -> {RECORDING | IDLE}.
            val recovering = persisted.copy(state = RecordingState.RECOVERING)
            when (decision) {
                RecoveryDecision.ResumeIntoNewSegment -> {
                    persist(recovering.apply(RecordingCommand.RECOVER_RESUME).startNewSegment())
                    if (startServiceOnResume) RecordingForegroundService.start(appContext)
                    report(RecoveryReport(persisted.activityId, decision, gap))
                    notifier.resumed(activityId, gap)
                }
                RecoveryDecision.PromptUser -> {
                    persist(recovering)
                    notifier.awaitingAnswer(activityId, gap)
                }
                RecoveryDecision.FinalizeAutomatically -> {
                    _session.value = null
                    sessions.delete(activityId)
                    // The activity still recorded points; fill its stats cache from them.
                    repository.recompute(activityId)
                    syncRequester.requestSync()
                    report(RecoveryReport(persisted.activityId, decision, gap))
                    notifier.finalised(activityId, gap)
                }
            }
            startupRecoveryDone = true
            decision
        }

    // ---- helpers --------------------------------------------------------------------------

    /** Applies [command] via the state machine, optionally transforming the result, and persists. */
    private fun advance(
        command: RecordingCommand,
        transform: (RecordingSession) -> RecordingSession = { it },
    ): RecordingSession {
        val current = _session.value
            ?: throw IllegalStateException("no active session for $command")
        val next = transform(current.apply(command))
        persist(next)
        return next
    }

    private fun report(report: RecoveryReport) {
        _recoveryReport.value = report
    }

    private fun persist(session: RecordingSession) {
        _session.value = session
        scope.launch { sessions.upsert(session.toEntity()) }
    }

    companion object {
        private const val TAG = "TrailogRecording"

        // The constructor is `internal` rather than `private` so recovery can be tested against
        // an in-memory database. `get` remains the only way the app itself builds one.

        @Volatile
        private var instance: AndroidRecordingEngine? = null

        fun get(context: Context): AndroidRecordingEngine =
            instance ?: synchronized(this) {
                instance ?: AndroidRecordingEngine(
                    context.applicationContext,
                    TrailogDatabase.get(context),
                ).also { instance = it }
            }
    }
}
