package io.github.martinzitka.trailog.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import io.github.martinzitka.trailog.data.ActivityRepository
import io.github.martinzitka.trailog.data.TrailogDatabase
import io.github.martinzitka.trailog.recording.AndroidRecordingEngine
import io.github.martinzitka.trailog.recording.NotificationRecoveryNotifier
import io.github.martinzitka.trailog.ui.nav.TrailogApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The single Activity. Hosts the Compose navigation scaffold ([TrailogApp]) — a bottom bar over
 * Record, History, Sensors and Settings, with Activity detail pushed from History.
 *
 * On every resume it asks the recording engine to reconcile any persisted session against the
 * recovery policy, so an interrupted activity is surfaced on the Record screen on next open
 * (CLAUDE.md / ADR 0004). The old M1.3 diagnostics harness has been replaced by the real Record
 * screen.
 */
class MainActivity : ComponentActivity() {

    private val engine by lazy { AndroidRecordingEngine.get(this) }
    private val repository by lazy { ActivityRepository(TrailogDatabase.get(this)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only on a genuine cold start, not on every configuration change.
        if (savedInstanceState == null) {
            backfillStaleStats()
            // Not on a configuration change: the intent that started us is already handled.
            handleRecoveryAction(intent)
        }
        setContent {
            TrailogApp()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleRecoveryAction(intent)
    }

    /**
     * The **Resume** action on the interrupted-session notification lands here rather than in a
     * receiver, because restarting the location foreground service needs the app in the
     * foreground. The engine checks the session is still awaiting an answer before acting.
     */
    private fun handleRecoveryAction(intent: Intent?) {
        if (intent?.action != NotificationRecoveryNotifier.ACTION_RESUME) return
        val activityId = intent.getStringExtra(NotificationRecoveryNotifier.EXTRA_ACTIVITY_ID) ?: return
        // Consumed: a later recreation of this Activity must not act on it again.
        setIntent(Intent(this, MainActivity::class.java))
        lifecycleScope.launch { engine.answerPrompt(activityId, resume = true) }
    }

    override fun onResume() {
        super.onResume()
        engine.reconcileOnAppOpen()
    }

    /**
     * Bring every activity's cached statistics up to the current algorithm: fill in the ones that
     * have none (the recordings the 1 → 2 migration created from raw points) and rebuild the ones
     * an older version of [io.github.martinzitka.trailog.core.stats.Statistics] computed. This is
     * how an improvement to the statistics reaches rides already recorded.
     *
     * Off the main thread (the statistics pass is real CPU work over every raw point) and
     * fire-and-forget: each activity is rebuilt and stamped on its own, so a run cut short by the
     * Activity going away resumes where it stopped on the next launch. Nothing is logged — no
     * counts, no ids, no coordinates.
     */
    private fun backfillStaleStats() {
        lifecycleScope.launch(Dispatchers.IO) {
            repository.recomputeStale()
        }
    }
}
