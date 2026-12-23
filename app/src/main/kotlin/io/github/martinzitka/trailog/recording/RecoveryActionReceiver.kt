package io.github.martinzitka.trailog.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The **Finish** action on the interrupted-session notification: saves the activity with what was
 * recorded, without opening the app. Not exported — only the notification's own PendingIntent can
 * reach it.
 *
 * The process may be fresh when this runs, so the engine re-runs startup recovery before acting,
 * and acts only if the session is still the one the notification was about and still awaiting an
 * answer. A notification left over from an answered prompt does nothing.
 */
class RecoveryActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != NotificationRecoveryNotifier.ACTION_FINISH) return
        val activityId = intent.getStringExtra(NotificationRecoveryNotifier.EXTRA_ACTIVITY_ID) ?: return

        val engine = AndroidRecordingEngine.get(context.applicationContext)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val acted = engine.answerPrompt(activityId, resume = false)
                Log.i(TAG, "notification finish acted=$acted")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "TrailogRecording"
    }
}
