package io.github.martinzitka.trailog.recording

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationRecoveryNotifierTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val notifier = NotificationRecoveryNotifier(app)

    private fun allowNotifications() = shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    private fun posted() = shadowOf(manager).allNotifications

    @Test
    fun `the question carries Resume and Finish on a channel of its own`() {
        allowNotifications()

        notifier.awaitingAnswer(ACTIVITY_ID, 60.minutes)

        val notification = posted().single()
        assertEquals(NotificationRecoveryNotifier.CHANNEL_ID, notification.channelId)
        assertNotNull(manager.getNotificationChannel(NotificationRecoveryNotifier.CHANNEL_ID))
        assertEquals(listOf("Resume", "Finish & save"), notification.actions.map { it.title.toString() })
        assertTrue(
            NotificationCompat.getContentText(notification).toString().contains("1h 0m"),
        )
    }

    @Test
    fun `a saved activity is reported with its gap`() {
        allowNotifications()

        notifier.finalised(ACTIVITY_ID, 4.hours + 10.minutes)

        val notification = posted().single()
        assertEquals("Interrupted activity saved", NotificationCompat.getContentTitle(notification).toString())
        assertTrue(NotificationCompat.getContentText(notification).toString().contains("4h 10m"))
    }

    @Test
    fun `a newer outcome replaces the older one, and clear withdraws it`() {
        allowNotifications()

        notifier.awaitingAnswer(ACTIVITY_ID, 60.minutes)
        notifier.resumed(ACTIVITY_ID, 4.minutes)
        assertEquals("Recording resumed", NotificationCompat.getContentTitle(posted().single()).toString())

        notifier.clear()
        assertTrue(posted().isEmpty())
    }

    @Test
    fun `nothing is posted without the notification permission`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        notifier.finalised(ACTIVITY_ID, 4.hours)

        assertTrue(posted().isEmpty())
    }

    private companion object {
        const val ACTIVITY_ID = "01a019c7-0fb5-7e30-a52e-b39db0c642b8"
    }
}
