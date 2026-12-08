package dev.openvm.app.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.openvm.app.R
import kotlin.math.roundToInt

// Bounds mirrored from the shared config contract (SPEC §2). The draft is
// validated by OpenVmConfig.validate() on every change, so the UI can only
// ever carry values the repository accepts.
private const val RAM_MIN_MIB = 256
private const val RAM_MAX_MIB = 2048
private const val RAM_STEP_MIB = 128
private const val CPUS_MIN = 1
private const val CPUS_MAX = 4
private const val FONT_SIZE_MIN = 12
private const val FONT_SIZE_MAX = 20

/**
 * Settings screen: VM resources (RAM slider 256-2048 MiB step 128, CPU count as
 * segmented buttons 1-4), terminal appearance (font size 12-20), behavior
 * toggles (auto start on boot, keep screen on) and the agent-browser endpoint
 * with inline URL validation.
 *
 * Self-contained: creates its own [SettingsViewModel] via `viewModel()`. All
 * feedback is inline text or chips — the app intentionally shows no transient
 * popups of any kind and no confirmation prompts (SPEC §2). Every control is
 * labeled and exposed to accessibility services (headings, switch roles,
 * slider state descriptions).
 */
@Composable
public fun SettingsScreen() {
    val viewModel: SettingsViewModel = viewModel(factory = SettingsViewModel.Factory)
    val state by viewModel.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            text = stringResource(R.string.s_title_settings),
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.semantics { heading() },
        )
        VmSection(state = state, viewModel = viewModel)
        UiSection(state = state, viewModel = viewModel)
        BehaviorSection(state = state, viewModel = viewModel)
        AgentBrowserSection(state = state, viewModel = viewModel)
        SaveSection(state = state, viewModel = viewModel)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VmSection(state: SettingsUiState, viewModel: SettingsViewModel) {
    SectionTitle(stringResource(R.string.s_section_vm))

    val ramValueText = stringResource(R.string.s_ram_value, state.draft.ramMiB)
    SettingLabel(
        label = stringResource(R.string.s_ram),
        value = ramValueText,
        hint = stringResource(R.string.s_ram_range),
    )
    Slider(
        value = state.draft.ramMiB.toFloat(),
        onValueChange = { raw ->
            val snapped = ((raw - RAM_MIN_MIB) / RAM_STEP_MIB).roundToInt() * RAM_STEP_MIB + RAM_MIN_MIB
            viewModel.update { it.copy(ramMiB = snapped.coerceIn(RAM_MIN_MIB, RAM_MAX_MIB)) }
        },
        valueRange = RAM_MIN_MIB.toFloat()..RAM_MAX_MIB.toFloat(),
        steps = (RAM_MAX_MIB - RAM_MIN_MIB) / RAM_STEP_MIB - 1,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { stateDescription = ramValueText },
    )

    SettingLabel(
        label = stringResource(R.string.s_cpus),
        value = state.draft.cpus.toString(),
        hint = stringResource(R.string.s_cpus_range),
    )
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        for (cpus in CPUS_MIN..CPUS_MAX) {
            SegmentedButton(
                selected = state.draft.cpus == cpus,
                onClick = { viewModel.update { it.copy(cpus = cpus) } },
                shape = SegmentedButtonDefaults.itemShape(
                    index = cpus - CPUS_MIN,
                    count = CPUS_MAX - CPUS_MIN + 1,
                ),
            ) {
                Text(text = cpus.toString())
            }
        }
    }
}

@Composable
private fun UiSection(state: SettingsUiState, viewModel: SettingsViewModel) {
    SectionTitle(stringResource(R.string.s_section_ui))

    val fontValueText = stringResource(R.string.s_fontsize_value, state.draft.fontSize)
    SettingLabel(
        label = stringResource(R.string.s_fontsize),
        value = fontValueText,
        hint = stringResource(R.string.s_fontsize_range),
    )
    Slider(
        value = state.draft.fontSize.toFloat(),
        onValueChange = { raw ->
            val snapped = FONT_SIZE_MIN + (raw - FONT_SIZE_MIN).roundToInt()
                .coerceIn(0, FONT_SIZE_MAX - FONT_SIZE_MIN)
            viewModel.update { it.copy(fontSize = snapped) }
        },
        valueRange = FONT_SIZE_MIN.toFloat()..FONT_SIZE_MAX.toFloat(),
        steps = FONT_SIZE_MAX - FONT_SIZE_MIN - 1,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { stateDescription = fontValueText },
    )
}

@Composable
private fun BehaviorSection(state: SettingsUiState, viewModel: SettingsViewModel) {
    SectionTitle(stringResource(R.string.s_section_behavior))
    SwitchRow(
        label = stringResource(R.string.s_autostart),
        checked = state.draft.autoStartOnBoot,
        onChecked = { checked -> viewModel.update { it.copy(autoStartOnBoot = checked) } },
    )
    SwitchRow(
        label = stringResource(R.string.s_keepscreenon),
        checked = state.draft.keepScreenOn,
        onChecked = { checked -> viewModel.update { it.copy(keepScreenOn = checked) } },
    )
}

/** Labeled switch row: the whole row is toggleable, so the switch itself is display-only. */
@Composable
private fun SwitchRow(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onChecked,
            )
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun AgentBrowserSection(state: SettingsUiState, viewModel: SettingsViewModel) {
    SectionTitle(stringResource(R.string.s_section_agentbrowser))
    val endpointInvalid = !SettingsRepository.isEndpointValid(state.draft.agentBrowserEndpoint)
    OutlinedTextField(
        value = state.draft.agentBrowserEndpoint,
        onValueChange = { value -> viewModel.update { it.copy(agentBrowserEndpoint = value) } },
        label = { Text(text = stringResource(R.string.s_endpoint)) },
        isError = endpointInvalid,
        supportingText = {
            if (endpointInvalid) {
                Text(
                    text = stringResource(R.string.s_endpoint_error),
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Text(
                    text = stringResource(R.string.s_endpoint_helper),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Done,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SaveSection(state: SettingsUiState, viewModel: SettingsViewModel) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = { viewModel.save() },
            enabled = state.canSave,
        ) {
            Text(text = stringResource(R.string.s_save))
        }
        if (state.showSaved) {
            SavedChip()
        }
    }
    if (state.dirty && !state.showSaved) {
        Text(
            text = stringResource(R.string.s_dirty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (state.errors.isNotEmpty()) {
        Text(
            text = stringResource(R.string.s_invalid_config),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        for (error in state.errors) {
            Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** Inline "Tersimpan" badge — a static surface, not a transient overlay. */
@Composable
private fun SavedChip() {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            text = stringResource(R.string.s_saved),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun SettingLabel(label: String, value: String, hint: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    if (hint != null) {
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { heading() },
    )
}
