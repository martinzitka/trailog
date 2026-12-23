package io.github.martinzitka.trailog.recording

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.martinzitka.trailog.R
import io.github.martinzitka.trailog.ui.MainActivity
import io.github.martinzitka.trailog.ui.format.Formatter
import kotlin.time.Duration

/**
 * Tells the user what startup recovery did with an interrupted recording (CLAUDE.md's recovery
 * table). Recovery often runs with no screen to show anything on — at boot, or when the system
 * restarts the killed service — so a notification is the only way the user hears about it there.
 *
 * An interface so the engine's recovery logic can be tested without posting anything.
 */
interface RecoveryNotifier {
    /** A short gap: recording resumed into a new segment on its own. */
    fun resumed(activityId: String, gap: Duration)

    /** A medium gap: nothing happens until the user picks Resume or Finish. */
    fun awaitingAnswer(activityId: String, gap: Duration)

    /** A long gap: the activity was saved with what had been recorded. */
    fun finalised(activityId: String, gap: Duration)

    /** The question was answered (in the app or from the notification); withdraw it. */
    fun clear()
}

/**
 * Posts [RecoveryNotifier] outcomes as notifications on their own channel, separate from the
 * ongoing recording notification — that one is low importance and goes away with the service,
 * while these must be seen after the fact.
 *
 * Silently does nothing when notifications are not allowed. The Record screen still shows the
 * prompt and the report, so nothing depends on a notification arriving.
 *
 * The prompt's **Resume** opens the app rather than resuming from a broadcast: restarting a
 * location foreground service from the background is refused on Android 14+ without background
 * location, and an Activity in the foreground is always allowed. **Finish** starts no service, so
 * it is a broadcast and the app stays closed.
 */
class NotificationRecoveryNotifier(context: Context) : RecoveryNotifier {

    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)

    // The gap is a duration, not a quantity with a unit system, so the default formatter is
    // exactly what the Record screen shows for the same gap.
    private val formatter = Formatter()

    override fun resumed(activityId: String, gap: Duration) = post(
        builder()
            .setContentTitle(context.getString(R.string.recovery_notification_resumed_title))
            .setContentText(context.getString(R.string.recovery_notification_resumed_text, gapText(gap))),
    )

    override fun awaitingAnswer(activityId: String, gap: Duration) {
        val text = context.getString(R.string.record_interrupted_body, gapText(gap))
        post(
            builder()
                .setContentTitle(context.getString(R.string.record_interrupted_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .addAction(
                    0,
                    context.getString(R.string.record_interrupted_resume),
                    resumeIntent(activityId),
                )
                .addAction(
                    0,
                    context.getString(R.string.record_interrupted_finish),
                    finishIntent(activityId),
                ),
        )
    }

    override fun finalised(activityId: String, gap: Duration) {
        val text = context.getString(R.string.recovery_notification_finalised_text, gapText(gap))
        post(
            builder()
                .setContentTitle(context.getString(R.string.recovery_notification_finalised_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)),
        )
    }

    override fun clear() = manager.cancel(NOTIFICATION_ID)

    private fun gapText(gap: Duration) = formatter.elapsedSince(gap.inWholeSeconds)

    private fun builder(): NotificationCompat.Builder {
        ensureChannel()
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
    }

    private fun post(builder: NotificationCompat.Builder) {
        if (!canPost()) return
        manager.notify(NOTIFICATION_ID, builder.build())
    }

    private fun canPost(): Boolean {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        return granted && manager.areNotificationsEnabled()
    }

    private fun ensureChannel() {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.recovery_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = context.getString(R.string.recovery_channel_description) },
        )
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_OPEN,
        Intent(context, MainActivity::class.java).addFlags(ACTIVITY_FLAGS),
        PENDING_FLAGS,
    )

    private fun resumeIntent(activityId: String): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_RESUME,
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_RESUME)
            .putExtra(EXTRA_ACTIVITY_ID, activityId)
            .addFlags(ACTIVITY_FLAGS),
        PENDING_FLAGS,
    )

    private fun finishIntent(activityId: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_FINISH,
        Intent(context, RecoveryActionReceiver::class.java)
            .setAction(ACTION_FINISH)
            .putExtra(EXTRA_ACTIVITY_ID, activityId),
        PENDING_FLAGS,
    )

    companion object {
        /** One recovery notification at a time: a newer outcome replaces an older one. */
        const val NOTIFICATION_ID = 2
        const val CHANNEL_ID = "recovery"

        const val ACTION_RESUME = "io.github.martinzitka.trailog.action.RECOVERY_RESUME"
        const val ACTION_FINISH = "io.github.martinzitka.trailog.action.RECOVERY_FINISH"
        const val EXTRA_ACTIVITY_ID = "activityId"

        private const val REQUEST_OPEN = 0
        private const val REQUEST_RESUME = 1
        private const val REQUEST_FINISH = 2

        private const val ACTIVITY_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        private const val PENDING_FLAGS =
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    }
}
