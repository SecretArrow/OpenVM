package dev.openvm.app.bridge

/** Lifecycle status of the on-device virtual machine (mirrors the engine wire values). */
enum class VmStatus {
    BOOTING,
    RUNNING,
    STOPPED,
    ERROR,
}

/**
 * Immutable snapshot of the VM state exposed by [EngineBridge.state].
 *
 * @param status coarse lifecycle stage
 * @param progress boot progress 0-100 (meaningful while [status] is [VmStatus.BOOTING])
 * @param message human-readable engine message (Indonesian; shown in the inline status
 *   chips — never in a Snackbar/Toast/popup, per the SPEC.md UI rules)
 */
data class VmState(
    val status: VmStatus,
    val progress: Int,
    val message: String,
)
