package dev.openvm.app.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.openvm.app.R
import dev.openvm.app.bridge.VmState
import dev.openvm.app.bridge.VmStatus
import dev.openvm.app.service.VmForegroundService

/**
 * Notification system for the OpenVM background service (SPEC section 2 & 4).
 *
 * Channels:
 * - [CH_STATUS]: persistent foreground-service + boot progress (low importance).
 * - [CH_EVENTS]: transient events such as "Boot selesai" / "VM berhenti".
 * - [CH_ERRORS]: critical failures (high importance per SPEC section 4).
 *
 * POST_NOTIFICATIONS is requested by the UI agent; if not granted,
 * [notify] no-ops via areNotificationsEnabled() instead of throwing.
 */
object Notifications {
    const val CH_STATUS = "vm_status"
    const val CH_EVENTS = "vm_events"
    const val CH_ERRORS = "vm_errors"

    const val ID_SERVICE = 1
    const val ID_PROGRESS = 2
    const val ID_EVENT_BASE = 1000

    private const val REQUEST_CODE_STOP = 11
    private const val REQUEST_CODE_RESTART = 12

    /** Creates the three channels. Idempotent; safe to call before every post. */
    fun ensureChannels(context: Context) {
        val nm = notificationManager(context)
        val status = NotificationChannel(
            CH_STATUS,
            context.getString(R.string.notif_channel_status_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notif_channel_status_desc)
            setShowBadge(false)
        }
        val events = NotificationChannel(
            CH_EVENTS,
            context.getString(R.string.notif_channel_events_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notif_channel_events_desc)
        }
        val errors = NotificationChannel(
            CH_ERRORS,
            context.getString(R.string.notif_channel_errors_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notif_channel_errors_desc)
        }
        nm.createNotificationChannels(listOf(status, events, errors))
    }

    /**
     * Persistent foreground-service notification (ongoing, low-importance
     * channel, actions Stop + Restart). Content adapts to the VM state.
     */
    fun serviceNotification(context: Context, state: VmState): Notification {
        ensureChannels(context)
        val message = state.message
        val (title, text) = when (state.status) {
            VmStatus.BOOTING -> context.getString(R.string.notif_booting_title) to
                message.ifBlank { context.getString(R.string.notif_booting_text) }
            VmStatus.RUNNING -> context.getString(R.string.notif_running_title) to
                message.ifBlank { context.getString(R.string.notif_running_text) }
            VmStatus.STOPPED -> context.getString(R.string.notif_stopped_title) to
                message.ifBlank { context.getString(R.string.notif_stopped_text) }
            VmStatus.ERROR -> context.getString(R.string.notif_error_title) to
                message.ifBlank { context.getString(R.string.notif_error_text) }
        }
        val builder = NotificationCompat.Builder(context, CH_STATUS)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(DeepLinks.terminalIntent(context))
            .addAction(
                0,
                context.getString(R.string.notif_action_stop),
                serviceAction(context, VmForegroundService.ACTION_STOP, REQUEST_CODE_STOP),
            )
            .addAction(
                0,
                context.getString(R.string.notif_action_restart),
                serviceAction(context, VmForegroundService.ACTION_RESTART, REQUEST_CODE_RESTART),
            )
        if (state.status == VmStatus.BOOTING) {
            builder.setProgress(100, state.progress.coerceIn(0, 100), false)
        }
        return builder.build()
    }

    /** Boot progress notification on [CH_STATUS]; caller posts it as [ID_PROGRESS]. */
    fun progress(context: Context, state: VmState): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CH_STATUS)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(context.getString(R.string.notif_booting_title))
            .setContentText(state.message.ifBlank { context.getString(R.string.notif_booting_text) })
            .setProgress(100, state.progress.coerceIn(0, 100), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(DeepLinks.terminalIntent(context))
            .build()
    }

    /** Transient event on [CH_EVENTS]: auto-cancel + deep link to the terminal. */
    fun event(context: Context, title: String, text: String): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CH_EVENTS)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setContentIntent(DeepLinks.terminalIntent(context))
            .build()
    }

    /** Critical failure on [CH_ERRORS] (high importance per SPEC section 4). */
    fun error(context: Context, title: String, text: String): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CH_ERRORS)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(DeepLinks.terminalIntent(context))
            .build()
    }

    /**
     * Posts a notification, silently skipping when notifications are disabled
     * (POST_NOTIFICATIONS not granted on API 33+) or revoked mid-flight.
     */
    fun notify(context: Context, id: Int, notification: Notification) {
        val nm = notificationManager(context)
        if (!nm.areNotificationsEnabled()) return
        try {
            nm.notify(id, notification)
        } catch (_: SecurityException) {
            // Permission revoked between the check and the post; ignore.
        }
    }

    private fun serviceAction(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, VmForegroundService::class.java).setAction(action)
        return PendingIntent.getService(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun smallIcon(context: Context): Int {
        // Use the app icon declared in the manifest; avoids a hard resource
        // dependency on launcher mipmaps created by the core agent.
        val icon = context.applicationInfo.icon
        return if (icon != 0) icon else android.R.drawable.ic_dialog_info
    }

    private fun notificationManager(context: Context): NotificationManager {
        val appContext = context.applicationContext
        return appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }
}
