package dev.openvm.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.openvm.app.R
import dev.openvm.app.bridge.VmState
import dev.openvm.app.bridge.VmStatus

// Status chip palette: one accent color per VM lifecycle stage.
private val StatusBooting = Color(0xFFFBBF24)
private val StatusRunning = Color(0xFF4ADE80)
private val StatusStopped = Color(0xFF94A3B8)
private val StatusError = Color(0xFFF87171)

/**
 * Inline VM status display: a row of chips under the status bar showing the current
 * [VmState] ("Memulai x%" / "Berjalan" / "Berhenti" / "Kesalahan") plus the engine
 * message when present. Per the SPEC.md UI rules this is the ONLY status surface in the
 * UI — no Snackbar, no Toast, no popup/dialog anywhere.
 */
@Composable
fun StatusChips(state: VmState, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusChip(
            label = statusLabel(state),
            containerColor = statusColor(state.status),
        )
        if (state.message.isNotBlank()) {
            StatusChip(
                label = state.message,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f, fill = false),
                singleLine = true,
            )
        }
    }
}

/** Localized label for the current VM status; booting includes the progress percentage. */
@Composable
private fun statusLabel(state: VmState): String = when (state.status) {
    VmStatus.BOOTING -> stringResource(R.string.status_booting_progress, state.progress.coerceIn(0, 100))
    VmStatus.RUNNING -> stringResource(R.string.status_running)
    VmStatus.STOPPED -> stringResource(R.string.status_stopped)
    VmStatus.ERROR -> stringResource(R.string.status_error)
}

/** Accent color for the current VM status. */
private fun statusColor(status: VmStatus): Color = when (status) {
    VmStatus.BOOTING -> StatusBooting
    VmStatus.RUNNING -> StatusRunning
    VmStatus.STOPPED -> StatusStopped
    VmStatus.ERROR -> StatusError
}

/**
 * One rounded inline chip: translucent tinted background in [containerColor] with the
 * label drawn in [contentColor] (defaults to the container accent, which stays readable
 * on the dark background at 16% alpha).
 */
@Composable
private fun StatusChip(
    label: String,
    containerColor: Color,
    contentColor: Color = containerColor,
    modifier: Modifier = Modifier,
    singleLine: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor.copy(alpha = 0.16f),
        contentColor = contentColor,
        modifier = modifier,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            maxLines = if (singleLine) 1 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
