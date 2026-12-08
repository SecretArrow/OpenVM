package dev.openvm.app

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import dev.openvm.app.config.ConfigKeys
import dev.openvm.app.ui.AppRoot
import dev.openvm.app.ui.OpenVMTheme
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The single Activity (singleTop): hosts the Compose shell (AppRoot), requests
 * the POST_NOTIFICATIONS runtime permission once on Android 13+, mirrors the
 * behavior.keepScreenOn setting onto window flags, and selects the terminal
 * tab for the openvm://terminal deep link.
 *
 * Per SPEC.md the status/notification UX lives in the notification channels and
 * the inline status chips — this Activity never shows dialogs for status.
 */
class MainActivity : ComponentActivity() {

    companion object {
        /** Tab requested by a deep link (AppRoot collects this flow). */
        private const val TAB_TERMINAL = 0
    }

    /** Tab selection requests coming from deep links / onNewIntent. */
    private val tabRequests = MutableStateFlow(TAB_TERMINAL)

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* result ignored: notifications degrade gracefully */ }

    private var keepScreenOnListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        maybeRequestNotificationPermission()
        applyKeepScreenOnSetting()
        handleDeepLink(intent)
        setContent {
            OpenVMTheme {
                AppRoot(tabRequests = tabRequests)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLink(intent)
    }

    override fun onDestroy() {
        keepScreenOnListener?.let { listener ->
            getSharedPreferences(ConfigKeys.PREFS_NAME, MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(listener)
        }
        keepScreenOnListener = null
        super.onDestroy()
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "openvm") {
            tabRequests.value = TAB_TERMINAL
        }
    }

    /** Android 13+: ask once for the notification permission so the VM status
     * notifications can show. Denied state degrades to in-app status chips. */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Mirrors behavior.keepScreenOn onto WindowManager flags, live. */
    private fun applyKeepScreenOnSetting() {
        val prefs = getSharedPreferences(ConfigKeys.PREFS_NAME, MODE_PRIVATE)
        fun sync() {
            if (prefs.getBoolean(ConfigKeys.BEHAVIOR_KEEP_SCREEN_ON, false)) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        sync()
        keepScreenOnListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> sync() }
            .also { prefs.registerOnSharedPreferenceChangeListener(it) }
    }
}
