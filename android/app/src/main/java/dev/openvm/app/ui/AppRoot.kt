package dev.openvm.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.openvm.app.R
import dev.openvm.app.engine.EngineController
import dev.openvm.app.insets.statusBarPaddingValues
import dev.openvm.app.service.EngineLocator
import dev.openvm.app.settings.SettingsScreen
import kotlinx.coroutines.flow.StateFlow

/** Tab indices for the bottom navigation. */
private const val TAB_TERMINAL = 0
private const val TAB_SETTINGS = 1

/**
 * App shell: inline status chips (below the status bar), the terminal or the
 * settings screen, and a bottom navigation bar. Insets follow the SPEC.md UI
 * rules (edge-to-edge; the chips row pads by the status-bar inset, the
 * navigation bar floats above the keyboard via imePadding) and there is no
 * Snackbar/Toast/popup anywhere — status lives only in the chips and the
 * notification system.
 *
 * @param tabRequests shared flow of tab selections requested by the host
 *   Activity (deep link openvm://terminal selects the terminal tab)
 */
@Composable
fun AppRoot(tabRequests: StateFlow<Int>, modifier: Modifier = Modifier) {
    var selected by rememberSaveable { mutableIntStateOf(TAB_TERMINAL) }
    LaunchedEffect(tabRequests) {
        tabRequests.collect { requested -> selected = requested }
    }

    val engine = rememberEngine()
    val state by engine.state.collectAsState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        StatusChips(
            state = state,
            modifier = Modifier.padding(top = statusBarPaddingValues().calculateTopPadding()),
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selected) {
                TAB_SETTINGS -> SettingsRoute()
                else -> TerminalScreen(controller = engine, modifier = Modifier.fillMaxSize())
            }
        }
        BottomNavigation(
            selected = selected,
            onSelect = { selected = it },
            modifier = Modifier.imePadding(),
        )
    }
}

/**
 * Resolves the process-wide engine (shared with the foreground service) as its
 * concrete [EngineController] so the terminal can attach the engine WebView.
 */
@Composable
private fun rememberEngine(): EngineController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(context, scope) {
        EngineLocator.get(context.applicationContext, scope) as EngineController
    }
}

@Composable
private fun BottomNavigation(selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    NavigationBar(modifier = modifier) {
        NavigationBarItem(
            selected = selected == TAB_TERMINAL,
            onClick = { onSelect(TAB_TERMINAL) },
            icon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
            label = { Text(stringResource(R.string.nav_terminal)) },
        )
        NavigationBarItem(
            selected = selected == TAB_SETTINGS,
            onClick = { onSelect(TAB_SETTINGS) },
            icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
            label = { Text(stringResource(R.string.nav_settings)) },
        )
    }
}

/**
 * Settings destination: the settings screen plus the battery-optimization
 * exemption action (SPEC.md section 4; the service must survive backgrounding).
 */
@Composable
private fun SettingsRoute(modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxSize()) {
        SettingsScreen()
        BatteryExemptionButton()
    }
}

@Composable
private fun BatteryExemptionButton(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    OutlinedButton(
        onClick = { requestBatteryExemption(context) },
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(stringResource(R.string.settings_battery_exemption))
    }
}

/** Best-effort exemption request; the system screen handles the confirmation. */
private fun requestBatteryExemption(context: Context) {
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        .setData(Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
        .onFailure { error ->
            if (error !is ActivityNotFoundException) {
                throw error
            }
            // No resolver for the action on this device: the exemption simply
            // stays unavailable; nothing is shown as a popup.
        }
}
