package dev.openvm.app.notify

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.openvm.app.R
import dev.openvm.app.bridge.VmState
import dev.openvm.app.bridge.VmStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric test for notification channels and builders (SPEC section 3:
 * Robolectric allowed ONLY for the notification channel test).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationsChannelsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `ensureChannels creates three channels with correct importance`() {
        Notifications.ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val byId = nm.notificationChannels.associateBy { it.id }
        assertEquals(NotificationManager.IMPORTANCE_LOW, byId.getValue(Notifications.CH_STATUS).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, byId.getValue(Notifications.CH_EVENTS).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, byId.getValue(Notifications.CH_ERRORS).importance)
    }

    @Test
    fun `ensureChannels is idempotent`() {
        Notifications.ensureChannels(context)
        Notifications.ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ours = nm.notificationChannels.filter { it.id in setOf(Notifications.CH_STATUS, Notifications.CH_EVENTS, Notifications.CH_ERRORS) }
        assertEquals(3, ours.size)
    }

    @Test
    fun `serviceNotification is ongoing with stop and restart actions`() {
        Notifications.ensureChannels(context)
        val state = VmState(status = VmStatus.RUNNING, progress = 100, message = "")
        val n = Notifications.serviceNotification(context, state)
        assertTrue((n.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertEquals(2, n.actions.size)
        assertEquals(context.getString(R.string.notif_action_stop), n.actions[0].title?.toString())
        assertEquals(context.getString(R.string.notif_action_restart), n.actions[1].title?.toString())
        assertNotNull(n.contentIntent)
    }

    @Test
    fun `progress notification targets status channel with progress`() {
        val state = VmState(status = VmStatus.BOOTING, progress = 42, message = "stage")
        val n = Notifications.progress(context, state)
        assertEquals(Notifications.CH_STATUS, n.channelId)
        // Builder.setProgress lands in the extras bundle (stable across API levels);
        // the Notification.progress* fields are read here via extras for portability.
        assertEquals(100, n.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(42, n.extras.getInt(Notification.EXTRA_PROGRESS))
        assertTrue((n.flags and Notification.FLAG_ONGOING_EVENT) != 0)
    }

    @Test
    fun `event notification auto-cancels on events channel`() {
        val n = Notifications.event(context, "Judul", "Isi peristiwa")
        assertEquals(Notifications.CH_EVENTS, n.channelId)
        assertTrue((n.flags and Notification.FLAG_AUTO_CANCEL) != 0)
        assertNotNull(n.contentIntent)
    }

    @Test
    fun `error notification targets errors channel`() {
        val n = Notifications.error(context, "Judul", "Isi kesalahan")
        assertEquals(Notifications.CH_ERRORS, n.channelId)
        assertNotNull(n.contentIntent)
    }
}
