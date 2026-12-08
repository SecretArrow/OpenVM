package dev.openvm.app.notify

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Deep links into OpenVM.
 *
 * `openvm://terminal` opens MainActivity through the manifest intent-filter
 * (scheme `openvm`, host `terminal`) registered by the core agent. If the
 * filter is missing at runtime, we fall back to the package launch intent so
 * a tap on any notification always brings the app forward.
 */
object DeepLinks {
    const val URI_TERMINAL = "openvm://terminal"
    const val SCHEME = "openvm"
    const val HOST_TERMINAL = "terminal"

    private const val REQUEST_CODE_TERMINAL = 1

    /**
     * PendingIntent used as notification contentIntent.
     *
     * Flag choices:
     * - Intent: FLAG_ACTIVITY_NEW_TASK (launched from the notification manager
     *   outside any activity context) | FLAG_ACTIVITY_SINGLE_TOP (reuse a
     *   top-most MainActivity instead of stacking a new one).
     * - PendingIntent: FLAG_IMMUTABLE (targetSdk 31+ best practice; the intent
     *   never changes after creation, no mutable-unspecified lint risk).
     */
    fun terminalIntent(context: Context): PendingIntent {
        val appContext = context.applicationContext
        val pm = appContext.packageManager
        val deepLink = Intent(Intent.ACTION_VIEW, Uri.parse(URI_TERMINAL))
            .setPackage(appContext.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val target = if (deepLink.resolveActivity(pm) != null) {
            deepLink
        } else {
            val launch = pm.getLaunchIntentForPackage(appContext.packageName) ?: deepLink
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            launch
        }
        return PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_TERMINAL,
            target,
            PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
