package dev.openvm.app.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import dev.openvm.app.R
import dev.openvm.app.config.ConfigKeys
import dev.openvm.app.notify.Notifications
import dev.openvm.app.service.VmForegroundService

/**
 * Starts the VM foreground service at BOOT_COMPLETED when auto-start is on.
 *
 * Settings contract (persisted by the settings agent, see
 * [ConfigKeys]): plain [SharedPreferences] file [ConfigKeys.PREFS_NAME]
 * ("openvm_settings"), keys mirroring the SPEC config keys verbatim, e.g.
 * [ConfigKeys.BEHAVIOR_AUTO_START_ON_BOOT] ("behavior.autoStartOnBoot",
 * boolean, default false).
 *
 * Android 12+ only allows starting a foreground service from BOOT_COMPLETED
 * with an exemption, and Android 15 additionally forbids the dataSync type
 * from BOOT_COMPLETED. Both surface as exceptions from
 * startForegroundService(); we catch them, log and post an error
 * notification instead of crashing (goAsync gives us time to finish).
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        /** SharedPreferences file name shared with the settings agent (ConfigKeys.PREFS_NAME). */
        const val SETTINGS_NAME = ConfigKeys.PREFS_NAME

        /** SPEC config key, verbatim; boolean, default false. */
        const val KEY_AUTO_START_ON_BOOT = ConfigKeys.BEHAVIOR_AUTO_START_ON_BOOT

        /** Dedicated notification slot for auto-start failures (events start at ID_EVENT_BASE). */
        const val AUTOSTART_ERROR_NOTIFICATION_ID = Notifications.ID_EVENT_BASE + 1

        private const val TAG = "OpenVMBoot"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        Thread {
            try {
                Notifications.ensureChannels(appContext)
                val prefs: SharedPreferences =
                    appContext.getSharedPreferences(SETTINGS_NAME, Context.MODE_PRIVATE)
                if (!prefs.getBoolean(KEY_AUTO_START_ON_BOOT, false)) return@Thread
                val service = Intent(appContext, VmForegroundService::class.java)
                    .setAction(VmForegroundService.ACTION_START)
                appContext.startForegroundService(service)
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException (API 31+) and the
                // Android 15 dataSync-from-BOOT restriction both land here.
                Log.w(TAG, "Failed to auto-start VM service on boot", e)
                Notifications.notify(
                    appContext,
                    AUTOSTART_ERROR_NOTIFICATION_ID,
                    Notifications.error(
                        appContext,
                        appContext.getString(R.string.notif_autostart_error_title),
                        appContext.getString(R.string.notif_autostart_error_text),
                    ),
                )
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
